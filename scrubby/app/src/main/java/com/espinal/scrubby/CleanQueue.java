package com.espinal.scrubby;

import java.util.ArrayList;
import java.util.List;

/** Shared state for one Deep Cache Clean run. */
final class CleanQueue {
    static final List<String> packages = new ArrayList<>();
    static final List<String> labels = new ArrayList<>();
    static int index;
    static volatile boolean running;
    static int cleaned, alreadyClean, skipped;
    static long cacheBefore;
    static boolean measured;
    static String lastSummary;

    private CleanQueue() {}

    static void start(List<String> pkgs, List<String> names, long before, boolean canMeasure) {
        packages.clear();
        packages.addAll(pkgs);
        labels.clear();
        labels.addAll(names);
        index = 0;
        cleaned = 0;
        alreadyClean = 0;
        skipped = 0;
        cacheBefore = before;
        measured = canMeasure;
        running = true;
    }

    static String currentPackage() {
        return index < packages.size() ? packages.get(index) : null;
    }

    static String currentLabel() {
        return index < labels.size() ? labels.get(index) : null;
    }
}
