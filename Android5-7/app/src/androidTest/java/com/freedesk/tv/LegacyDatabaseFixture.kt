package com.freedesk.tv

/** Produce an actual historical schema inside an isolated test database, retaining its existing rows. */
internal fun LibraryStore.prepareLegacySchema(version: Int) {
    require(databaseName != "freedesk.db" && version in 4..12)
    val db = writableDatabase
    db.beginTransaction()
    try {
        db.execSQL("DROP INDEX favorites_updated_desc")
        db.execSQL("DROP INDEX history_updated_desc")
        if (version < 10) db.execSQL("DROP TABLE migration_undo")
        if (version < 9) {
            db.execSQL("DROP TABLE config_snapshots"); db.execSQL("DROP TABLE repositories")
        } else if (version < 12) {
            db.execSQL("CREATE TABLE old_config_snapshots(repository_id TEXT NOT NULL, revision INTEGER NOT NULL, digest TEXT NOT NULL, raw TEXT NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(repository_id,revision))")
            db.execSQL("INSERT INTO old_config_snapshots SELECT repository_id,revision,digest,raw,created FROM config_snapshots")
            db.execSQL("DROP TABLE config_snapshots"); db.execSQL("ALTER TABLE old_config_snapshots RENAME TO config_snapshots")
        }
        if (version < 7) for (table in listOf("music_tracks", "music_scans", "music_scan_items")) db.execSQL("DROP TABLE $table")
        else if (version == 7) {
            db.execSQL("CREATE TABLE old_music_tracks(id TEXT PRIMARY KEY,location_id TEXT NOT NULL,location_name TEXT NOT NULL DEFAULT '',path TEXT NOT NULL,title TEXT NOT NULL,payload TEXT NOT NULL,available INTEGER NOT NULL,generation TEXT NOT NULL,UNIQUE(location_id,path))")
            db.execSQL("INSERT INTO old_music_tracks SELECT id,location_id,location_name,path,title,payload,available,generation FROM music_tracks")
            db.execSQL("DROP TABLE music_tracks"); db.execSQL("ALTER TABLE old_music_tracks RENAME TO music_tracks")
            db.execSQL("CREATE INDEX music_tracks_location_title ON music_tracks(location_id,title,id)")
        }
        if (version >= 8) {
            val columns = "id,location_id,location_name,path,title,payload,available,generation,artist,album,album_artist,duration,disc,track,year,format"
            db.execSQL("CREATE TABLE old_music_tracks(id TEXT PRIMARY KEY,location_id TEXT NOT NULL,location_name TEXT NOT NULL DEFAULT '',path TEXT NOT NULL,title TEXT NOT NULL,payload TEXT NOT NULL,available INTEGER NOT NULL,generation TEXT NOT NULL,artist TEXT NOT NULL DEFAULT '',album TEXT NOT NULL DEFAULT '',album_artist TEXT NOT NULL DEFAULT '',duration INTEGER NOT NULL DEFAULT 0,disc INTEGER NOT NULL DEFAULT 0,track INTEGER NOT NULL DEFAULT 0,year INTEGER NOT NULL DEFAULT 0,format TEXT NOT NULL DEFAULT '',UNIQUE(location_id,path))")
            db.execSQL("INSERT INTO old_music_tracks SELECT $columns FROM music_tracks")
            db.execSQL("DROP TABLE music_tracks"); db.execSQL("ALTER TABLE old_music_tracks RENAME TO music_tracks")
            db.execSQL("CREATE INDEX music_tracks_location_title ON music_tracks(location_id,title,id)")
            db.execSQL("CREATE INDEX music_tracks_location_album ON music_tracks(location_id,album,disc,track,title,id)")
            db.execSQL("CREATE INDEX music_tracks_location_artist ON music_tracks(location_id,artist,title,id)")
        }
        if (version < 6) db.execSQL("DROP TABLE music_locations")
        if (version < 5) db.execSQL("DROP TABLE playlists")
        db.version = version
        db.setTransactionSuccessful()
    } finally { db.endTransaction() }
}
