package com.github.catvod.spider;

/** Owned package has an Init class, but no optional init(Context) hook. */
public class Init {
    public static void init(String unrelatedOverload) {
        throw new IllegalStateException("Wrong Init overload must never be called");
    }
}
