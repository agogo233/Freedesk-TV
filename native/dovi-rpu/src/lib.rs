use std::cell::RefCell;

use dolby_vision::rpu::ConversionMode;
use dolby_vision::rpu::dovi_rpu::DoviRpu;
use dolby_vision::rpu::extension_metadata::blocks::ExtMetadataBlock;
use jni::JNIEnv;
use jni::objects::{JByteArray, JByteBuffer, JClass, JIntArray};
use jni::sys::{jboolean, jbyteArray, jint, jstring, JNI_FALSE, JNI_TRUE};

const MAX_RPU_BYTES: usize = 65_536;
const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;
const NALU_TYPE_RPU: u8 = 62;
const NALU_TYPE_EL: u8 = 63;

// transform flags
const FLAG_DO_PROBE: jint = 0x01;
const FLAG_CONVERT_P7_TO_81: jint = 0x02;
const FLAG_REMOVE_L5: jint = 0x04;
const FLAG_EXTRACT_L1: jint = 0x08;
const FLAG_SNOOP_L1_ONLY: jint = 0x10;

// route modes for HVCC frame processor
const ROUTE_PASSTHROUGH_P7: jint = 0;
const ROUTE_CONVERT_P7_TO_81: jint = 1;
#[allow(dead_code)]
const ROUTE_STRIP_TO_HDR10_BL: jint = 2;
const ROUTE_STRIP_WITH_L1_FOR_SDR: jint = 3;

// status bits returned in outMeta[1]
const STATUS_SAW_RPU: jint = 0x01;
const STATUS_SAW_EL: jint = 0x02;
const STATUS_RPU_CONVERTED: jint = 0x04;
const STATUS_RPU_CONVERT_FAILED: jint = 0x08;
const STATUS_EXTRACTED_L1: jint = 0x10;
const STATUS_PASSTHROUGH: jint = 0x20;

thread_local! {
    static SCRATCH_IN: RefCell<Vec<u8>> = RefCell::new(Vec::with_capacity(4096));
}

/// 复用线程局部缓冲从 JVM ByteArray 拷贝切片，彻底消除每帧 i8->u8 二次堆分配。
fn with_byte_array_slice<R>(
    env: &JNIEnv,
    data: &JByteArray,
    offset: jint,
    length: jint,
    f: impl FnOnce(&[u8]) -> R,
) -> Option<R> {
    if offset < 0 || length <= 0 || (length as usize) > MAX_RPU_BYTES {
        return None;
    }
    let arr_len = env.get_array_length(data).ok()?;
    let end = offset.checked_add(length)?;
    if end > arr_len {
        return None;
    }
    let len = length as usize;
    SCRATCH_IN.with(|cell| {
        let mut buf = cell.borrow_mut();
        if buf.len() < len {
            buf.resize(len, 0u8);
        }
        // SAFETY: i8 and u8 have identical size and alignment (1 byte); buf has at least `len` initialized bytes.
        let dst_i8 = unsafe { std::slice::from_raw_parts_mut(buf.as_mut_ptr() as *mut i8, len) };
        if env.get_byte_array_region(data, offset, dst_i8).is_err() {
            return None;
        }
        Some(f(&buf[..len]))
    })
}

fn parse_rpu_any(slice: &[u8]) -> Option<DoviRpu> {
    if slice.len() >= 2 && ((slice[0] >> 1) & 0x3F) == NALU_TYPE_RPU {
        DoviRpu::parse_unspec62_nalu(slice).ok()
    } else {
        DoviRpu::parse_rpu(slice).ok()
    }
}

fn encode_probe_flags(rpu: &DoviRpu) -> jint {
    let profile = (rpu.dovi_profile & 0x0F) as i32;
    let is_fel = rpu.dovi_profile == 7 && !rpu.header.disable_residual_flag;
    let has_cm40 = rpu
        .vdr_dm_data
        .as_ref()
        .and_then(|dm| dm.cmv40_metadata.as_ref())
        .is_some();
    let has_l5 = rpu
        .vdr_dm_data
        .as_ref()
        .and_then(|dm| dm.get_block(5))
        .map(|blk| match blk {
            ExtMetadataBlock::Level5(l5) => {
                l5.active_area_left_offset != 0
                    || l5.active_area_right_offset != 0
                    || l5.active_area_top_offset != 0
                    || l5.active_area_bottom_offset != 0
            }
            _ => false,
        })
        .unwrap_or(false);

    let mut flags: i32 = 0x01; // bit 0: valid
    flags |= (profile & 0x0F) << 1; // bits 1..4: profile
    if is_fel {
        flags |= 0x20; // bit 5: FEL
    }
    if has_cm40 {
        flags |= 0x40; // bit 6: CMv4.0
    }
    if has_l5 {
        flags |= 0x80; // bit 7: non-zero L5
    }
    flags
}

fn extract_l1_pq_from_rpu(rpu: &DoviRpu) -> Option<[jint; 3]> {
    match rpu.vdr_dm_data.as_ref().and_then(|dm| dm.get_block(1)) {
        Some(ExtMetadataBlock::Level1(blk)) => Some([
            blk.min_pq as jint,
            blk.max_pq as jint,
            blk.avg_pq as jint,
        ]),
        _ => None,
    }
}

#[inline]
fn hevc_nalu_type(first_byte: u8) -> u8 {
    (first_byte >> 1) & 0x3F
}

#[inline]
fn read_be_u32(slice: &[u8], offset: usize) -> usize {
    u32::from_be_bytes([
        slice[offset],
        slice[offset + 1],
        slice[offset + 2],
        slice[offset + 3],
    ]) as usize
}

#[inline]
fn write_be_u32(dst: &mut [u8], offset: usize, val: usize) {
    let bytes = (val as u32).to_be_bytes();
    dst[offset..offset + 4].copy_from_slice(&bytes);
}

#[no_mangle]
pub extern "system" fn Java_com_freedesk_tv_DoviRpuNative_nativeGetVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    match env.new_string("libdovi-3.4-zerocopy") {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_freedesk_tv_DoviRpuNative_nativeProbeRpu(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    offset: jint,
    length: jint,
) -> jint {
    with_byte_array_slice(&env, &data, offset, length, |bytes| {
        parse_rpu_any(bytes).map(|rpu| encode_probe_flags(&rpu)).unwrap_or(0)
    })
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_freedesk_tv_DoviRpuNative_nativeConvertP7ToP81(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    offset: jint,
    length: jint,
    remove_l5: jboolean,
) -> jbyteArray {
    let encoded = with_byte_array_slice(&env, &data, offset, length, |bytes| {
        let mut rpu = parse_rpu_any(bytes)?;
        if rpu.convert_with_mode(ConversionMode::To81).is_err() {
            return None;
        }
        if remove_l5 != JNI_FALSE {
            let _ = rpu.crop();
        }
        let out = rpu.write_hevc_unspec62_nalu().ok()?;
        if out.is_empty() { None } else { Some(out) }
    })
    .flatten();

    match encoded {
        Some(v) => match env.byte_array_from_slice(&v) {
            Ok(arr) => arr.into_raw(),
            Err(_) => std::ptr::null_mut(),
        },
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_freedesk_tv_DoviRpuNative_nativeExtractL1Pq(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    offset: jint,
    length: jint,
    out_l1: JIntArray,
) -> jboolean {
    let out_len = match env.get_array_length(&out_l1) {
        Ok(n) if n >= 3 => n,
        _ => return JNI_FALSE,
    };
    let _ = out_len;
    let l1 = with_byte_array_slice(&env, &data, offset, length, |bytes| {
        let rpu = parse_rpu_any(bytes)?;
        extract_l1_pq_from_rpu(&rpu)
    })
    .flatten();

    match l1 {
        Some(vals) if env.set_int_array_region(&out_l1, 0, &vals).is_ok() => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

/// 单次 Parse 零拷贝融合变换（DirectByteBuffer）：
/// 一次 parse 同时完成 Probe + L1 提取 + P7->8.1 改写，直接写入 outBuf，零 JVM 数组分配。
/// outMeta[6] = [writtenLen, probeFlags, l1Extracted(0/1), minPq, maxPq, avgPq]
#[no_mangle]
pub extern "system" fn Java_com_freedesk_tv_DoviRpuNative_nativeTransformRpuDirect(
    env: JNIEnv,
    _class: JClass,
    in_buf: JByteBuffer,
    in_len: jint,
    flags: jint,
    out_buf: JByteBuffer,
    out_meta: JIntArray,
) -> jint {
    if in_len <= 0 || (in_len as usize) > MAX_RPU_BYTES {
        return -1;
    }
    let meta_len = match env.get_array_length(&out_meta) {
        Ok(n) if n >= 6 => n,
        _ => return -1,
    };
    let _ = meta_len;

    let in_ptr = match env.get_direct_buffer_address(&in_buf) {
        Ok(p) if !p.is_null() => p,
        _ => return -1,
    };
    let in_cap = match env.get_direct_buffer_capacity(&in_buf) {
        Ok(c) if c >= in_len as usize => c,
        _ => return -1,
    };
    let _ = in_cap;

    // SAFETY: JNI verified non-null direct buffer with capacity >= in_len.
    let in_slice = unsafe { std::slice::from_raw_parts(in_ptr, in_len as usize) };
    let mut rpu = match parse_rpu_any(in_slice) {
        Some(r) => r,
        None => return -1,
    };

    let mut meta: [jint; 6] = [0; 6];
    if (flags & FLAG_DO_PROBE) != 0 {
        meta[1] = encode_probe_flags(&rpu);
    }
    if (flags & FLAG_EXTRACT_L1) != 0 {
        if let Some(l1) = extract_l1_pq_from_rpu(&rpu) {
            meta[2] = 1;
            meta[3] = l1[0];
            meta[4] = l1[1];
            meta[5] = l1[2];
        }
    }

    let mut written: jint = 0;
    if (flags & FLAG_CONVERT_P7_TO_81) != 0 {
        let out_ptr = match env.get_direct_buffer_address(&out_buf) {
            Ok(p) if !p.is_null() => p,
            _ => return -1,
        };
        let out_cap = match env.get_direct_buffer_capacity(&out_buf) {
            Ok(c) => c,
            _ => return -1,
        };
        if rpu.convert_with_mode(ConversionMode::To81).is_err() {
            let _ = env.set_int_array_region(&out_meta, 0, &meta);
            return -2;
        }
        if (flags & FLAG_REMOVE_L5) != 0 {
            let _ = rpu.crop();
        }
        let encoded = match rpu.write_hevc_unspec62_nalu() {
            Ok(v) if !v.is_empty() && v.len() <= out_cap => v,
            _ => {
                let _ = env.set_int_array_region(&out_meta, 0, &meta);
                return -2;
            }
        };
        // SAFETY: JNI verified non-null direct buffer with capacity >= encoded.len().
        let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr, encoded.len()) };
        out_slice.copy_from_slice(&encoded);
        written = encoded.len() as jint;
        meta[0] = written;
    }

    if env.set_int_array_region(&out_meta, 0, &meta).is_err() {
        return -1;
    }
    written
}

/// 整帧 HVCC 访问单元零拷贝处理（DirectByteBuffer）：
/// 单次 JNI 调用完成：结构校验 -> EL 剥离 -> RPU 单次 Parse 探测/L1/P7->8.1 改写 -> BL 透传输出。
/// outMeta[6] = [outLen, statusMask, probeFlags, minPq, maxPq, avgPq]
/// 返回值 >= 0 表示输出字节数；-3 表示输出缓冲容量不足；-1 表示参数错误。
#[no_mangle]
pub extern "system" fn Java_com_freedesk_tv_DoviRpuNative_nativeProcessHvccFrameDirect(
    env: JNIEnv,
    _class: JClass,
    in_buf: JByteBuffer,
    in_len: jint,
    route_mode: jint,
    flags: jint,
    out_buf: JByteBuffer,
    out_meta: JIntArray,
) -> jint {
    if in_len <= 0 || (in_len as usize) > MAX_FRAME_BYTES {
        return -1;
    }
    let meta_len = match env.get_array_length(&out_meta) {
        Ok(n) if n >= 6 => n,
        _ => return -1,
    };
    let _ = meta_len;

    let in_ptr = match env.get_direct_buffer_address(&in_buf) {
        Ok(p) if !p.is_null() => p,
        _ => return -1,
    };
    let in_cap = match env.get_direct_buffer_capacity(&in_buf) {
        Ok(c) if c >= in_len as usize => c,
        _ => return -1,
    };
    let _ = in_cap;

    let out_ptr = match env.get_direct_buffer_address(&out_buf) {
        Ok(p) if !p.is_null() => p,
        _ => return -1,
    };
    let out_cap = match env.get_direct_buffer_capacity(&out_buf) {
        Ok(c) => c,
        _ => return -1,
    };

    let len = in_len as usize;
    // SAFETY: JNI verified non-null direct buffers and bounds.
    let input = unsafe { std::slice::from_raw_parts(in_ptr, len) };
    let output = unsafe { std::slice::from_raw_parts_mut(out_ptr, out_cap) };

    // 第一遍：校验 HVCC 长度前缀完整性并快速定位是否存在 RPU/EL
    let mut scan = 0usize;
    let mut has_rpu = false;
    let mut has_el = false;
    let mut valid_hvcc = true;
    while scan + 4 <= len {
        let nalu_len = read_be_u32(input, scan);
        if nalu_len == 0 || scan + 4 + nalu_len > len {
            valid_hvcc = false;
            break;
        }
        let nal_type = hevc_nalu_type(input[scan + 4]);
        if nal_type == NALU_TYPE_RPU {
            has_rpu = true;
        } else if nal_type == NALU_TYPE_EL {
            has_el = true;
        }
        scan += 4 + nalu_len;
    }
    if scan != len {
        valid_hvcc = false;
    }

    let mut meta: [jint; 6] = [0; 6];
    let need_probe = (flags & FLAG_DO_PROBE) != 0;
    let remove_l5 = (flags & FLAG_REMOVE_L5) != 0;
    let snoop_l1_only = (flags & FLAG_SNOOP_L1_ONLY) != 0;

    if !valid_hvcc || (!has_rpu && !has_el) {
        meta[0] = in_len;
        meta[1] = STATUS_PASSTHROUGH;
        let _ = env.set_int_array_region(&out_meta, 0, &meta);
        return in_len;
    }

    let mut status: jint = 0;
    if has_rpu {
        status |= STATUS_SAW_RPU;
    }
    if has_el {
        status |= STATUS_SAW_EL;
    }

    // 仅窃听模式或 P7 直通：原样透传码流（标记 STATUS_PASSTHROUGH 避免无意义拷贝），仅单次 Parse RPU 提取探查/L1
    if snoop_l1_only || route_mode == ROUTE_PASSTHROUGH_P7 {
        let mut pos = 0usize;
        let mut probed = false;
        let mut extracted_l1 = false;
        while pos + 4 <= len {
            let nalu_len = read_be_u32(input, pos);
            let nal_start = pos + 4;
            if hevc_nalu_type(input[nal_start]) == NALU_TYPE_RPU
                && ((need_probe && !probed) || (snoop_l1_only && !extracted_l1))
            {
                if let Some(rpu) = parse_rpu_any(&input[nal_start..nal_start + nalu_len]) {
                    if need_probe && !probed {
                        meta[2] = encode_probe_flags(&rpu);
                        probed = true;
                    }
                    if snoop_l1_only && !extracted_l1 {
                        if let Some(l1) = extract_l1_pq_from_rpu(&rpu) {
                            status |= STATUS_EXTRACTED_L1;
                            meta[3] = l1[0];
                            meta[4] = l1[1];
                            meta[5] = l1[2];
                            extracted_l1 = true;
                        }
                    }
                }
            }
            pos = nal_start + nalu_len;
        }
        meta[0] = in_len;
        meta[1] = status | STATUS_PASSTHROUGH;
        if env.set_int_array_region(&out_meta, 0, &meta).is_err() {
            return -1;
        }
        return in_len;
    }

    // 改写 / 剥离模式：直接写入 outBuf
    let mut out_pos = 0usize;
    let mut pos = 0usize;
    let mut probed = false;
    let mut extracted_l1 = false;
    while pos + 4 <= len {
        let nalu_len = read_be_u32(input, pos);
        let nal_start = pos + 4;
        let nal_type = hevc_nalu_type(input[nal_start]);
        match nal_type {
            NALU_TYPE_EL => {
                // 跳过增强层
            }
            NALU_TYPE_RPU => {
                let rpu_slice = &input[nal_start..nal_start + nalu_len];
                let need_parse = (need_probe && !probed)
                    || route_mode == ROUTE_CONVERT_P7_TO_81
                    || (route_mode == ROUTE_STRIP_WITH_L1_FOR_SDR && !extracted_l1);
                if need_parse {
                    if let Some(mut rpu) = parse_rpu_any(rpu_slice) {
                        if need_probe && !probed {
                            meta[2] = encode_probe_flags(&rpu);
                            probed = true;
                        }
                        if route_mode == ROUTE_STRIP_WITH_L1_FOR_SDR && !extracted_l1 {
                            if let Some(l1) = extract_l1_pq_from_rpu(&rpu) {
                                status |= STATUS_EXTRACTED_L1;
                                meta[3] = l1[0];
                                meta[4] = l1[1];
                                meta[5] = l1[2];
                                extracted_l1 = true;
                            }
                        } else if route_mode == ROUTE_CONVERT_P7_TO_81 {
                            if rpu.convert_with_mode(ConversionMode::To81).is_ok() {
                                if remove_l5 {
                                    let _ = rpu.crop();
                                }
                                match rpu.write_hevc_unspec62_nalu() {
                                    Ok(encoded) if !encoded.is_empty() => {
                                        if out_pos + 4 + encoded.len() > out_cap {
                                            return -3;
                                        }
                                        write_be_u32(output, out_pos, encoded.len());
                                        output[out_pos + 4..out_pos + 4 + encoded.len()]
                                            .copy_from_slice(&encoded);
                                        out_pos += 4 + encoded.len();
                                        status |= STATUS_RPU_CONVERTED;
                                    }
                                    _ => {
                                        status |= STATUS_RPU_CONVERT_FAILED;
                                    }
                                }
                            } else {
                                status |= STATUS_RPU_CONVERT_FAILED;
                            }
                        }
                    } else if route_mode == ROUTE_CONVERT_P7_TO_81 {
                        status |= STATUS_RPU_CONVERT_FAILED;
                    }
                }
            }
            _ => {
                let chunk_size = 4 + nalu_len;
                if out_pos + chunk_size > out_cap {
                    return -3;
                }
                output[out_pos..out_pos + chunk_size].copy_from_slice(&input[pos..pos + chunk_size]);
                out_pos += chunk_size;
            }
        }
        pos = nal_start + nalu_len;
    }

    meta[0] = out_pos as jint;
    meta[1] = status;
    if env.set_int_array_region(&out_meta, 0, &meta).is_err() {
        return -1;
    }
    out_pos as jint
}
