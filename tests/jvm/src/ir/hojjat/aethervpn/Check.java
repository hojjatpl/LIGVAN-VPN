package ir.hojjat.aethervpn;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Minimal assertion kit for the plain-main Phase 0 harness (no JUnit offline). */
final class Check {
    static int passed;
    static final List<String> failures = new ArrayList<String>();

    private Check() {}

    static void that(String name, boolean condition) {
        that(name, condition, "");
    }

    static void that(String name, boolean condition, String detail) {
        if (condition) {
            passed++;
        } else {
            failures.add(name + (detail.isEmpty() ? "" : " -- " + detail));
            System.out.println("FAIL: " + name
                    + (detail.isEmpty() ? "" : " -- " + detail));
        }
    }

    static void eq(String name, Object expected, Object actual) {
        that(name, Objects.equals(expected, actual),
                "expected <" + expected + "> but was <" + actual + ">");
    }

    static void section(String title) {
        System.out.println("== " + title);
    }
}
