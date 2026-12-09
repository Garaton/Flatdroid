package com.garathon.flatdroid.launcher;

import java.io.File;

/** The JNI function of fdreopen.c as MemfdReopen.kt declares it (the class name makes its JNI name). */
class MemfdReopen {
    static native int check();
}

/**
 * Checks fdreopen.c on a Linux host (fdwalk/test.sh builds and runs it): a desktop Linux lets a
 * process reopen its own memfd, and the check leaves no descriptor open.
 */
public class FdreopenTest {
    public static void main(String[] args) {
        System.load(args[0]);
        int before = new File("/proc/self/fd").list().length;
        int first = MemfdReopen.check();
        int second = MemfdReopen.check();
        int after = new File("/proc/self/fd").list().length;
        boolean ok = first == 0 && second == 0 && before == after;
        System.out.println((ok ? "ok   " : "FAIL ") + "reopened (" + first + ", " + second + "), descriptors " + before + " -> " + after);
        if (!ok) System.exit(1);
    }
}
