package ir.hojjat.aethervpn;

import java.util.ArrayList;
import java.util.List;

/**
 * Source-level helpers for the Phase 0 tests: string-literal extraction
 * (Java + Kotlin files), Persian-script detection, and verbatim method
 * extraction so exitMode/setExitMode can be executed without compiling
 * the whole Android service.
 *
 * Known limits: Kotlin string templates are returned raw (a template
 * containing a quote would end the literal early); char literals are
 * skipped. Both are fine for the current tree and fail loudly via the
 * literal-count sanity check if the tree outgrows them.
 */
final class SourceScan {
    private SourceScan() {}

    static boolean hasPersianScript(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x0600 && c <= 0x06FF)   // Arabic/Persian block (incl. digits, ،؛؟)
                    || (c >= 0x0750 && c <= 0x077F)
                    || (c >= 0x08A0 && c <= 0x08FF)
                    || (c >= 0xFB50 && c <= 0xFDFF)
                    || (c >= 0xFE70 && c <= 0xFEFF)) {
                return true;
            }
        }
        return false;
    }

    /** All decoded string literals in a Java/Kotlin source file. */
    static List<String> stringLiterals(String src) {
        List<String> out = new ArrayList<String>();
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                int j = src.indexOf('\n', i);
                i = j < 0 ? n : j;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int j = src.indexOf("*/", i + 2);
                i = j < 0 ? n : j + 2;
            } else if (c == '"' && src.startsWith("\"\"\"", i)) {
                int j = src.indexOf("\"\"\"", i + 3);
                if (j < 0) break;
                out.add(src.substring(i + 3, j));
                i = j + 3;
            } else if (c == '"') {
                StringBuilder sb = new StringBuilder();
                int j = i + 1;
                while (j < n && src.charAt(j) != '"') {
                    if (src.charAt(j) == '\\' && j + 1 < n) {
                        j = appendEscape(src, j, sb);
                    } else {
                        sb.append(src.charAt(j));
                        j++;
                    }
                }
                out.add(sb.toString());
                i = j + 1;
            } else if (c == '\'') {
                int j = i + 1;
                while (j < n && src.charAt(j) != '\'') {
                    if (src.charAt(j) == '\\') j++;
                    j++;
                }
                i = j + 1;
            } else {
                i++;
            }
        }
        return out;
    }

    /** src[j] is the backslash; returns index just past the escape. */
    private static int appendEscape(String src, int j, StringBuilder sb) {
        char e = src.charAt(j + 1);
        switch (e) {
            case 'n': sb.append('\n'); return j + 2;
            case 't': sb.append('\t'); return j + 2;
            case 'r': sb.append('\r'); return j + 2;
            case 'b': sb.append('\b'); return j + 2;
            case 'f': sb.append('\f'); return j + 2;
            case 'u': {
                int k = j + 1;
                while (k < src.length() && src.charAt(k) == 'u') k++;
                if (k + 4 <= src.length()) {
                    try {
                        sb.append((char) Integer.parseInt(src.substring(k, k + 4), 16));
                        return k + 4;
                    } catch (NumberFormatException ignored) { /* fall through */ }
                }
                sb.append('u');
                return j + 2;
            }
            default: sb.append(e); return j + 2;
        }
    }

    /**
     * Verbatim text of the method whose declaration starts with the given
     * signature prefix (e.g. "static String exitMode(SharedPreferences p)"),
     * brace-matched while skipping strings, chars and comments.
     * Returns null if not found — callers must fail, never skip.
     */
    static String extractMethod(String src, String signaturePrefix) {
        int start = src.indexOf(signaturePrefix);
        if (start < 0) return null;
        int brace = src.indexOf('{', start);
        if (brace < 0) return null;
        int depth = 0, i = brace, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                int j = src.indexOf('\n', i);
                i = j < 0 ? n : j;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int j = src.indexOf("*/", i + 2);
                i = j < 0 ? n : j + 2;
            } else if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
            } else if (c == '{') {
                depth++; i++;
            } else if (c == '}') {
                depth--; i++;
                if (depth == 0) return src.substring(start, i);
            } else {
                i++;
            }
        }
        return null;
    }

    private static int skipQuoted(String src, int i, char quote) {
        int j = i + 1, n = src.length();
        while (j < n && src.charAt(j) != quote) {
            if (src.charAt(j) == '\\') j++;
            j++;
        }
        return Math.min(j + 1, n);
    }
}
