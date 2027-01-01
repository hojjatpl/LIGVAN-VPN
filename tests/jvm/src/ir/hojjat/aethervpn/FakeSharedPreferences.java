package ir.hojjat.aethervpn;

import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * In-memory SharedPreferences with Android semantics that matter here:
 * putString(key, null) removes the key; apply()/commit() make staged
 * edits visible to later reads in the same process.
 */
final class FakeSharedPreferences implements SharedPreferences {
    private final Map<String, Object> values = new HashMap<String, Object>();

    @Override public String getString(String key, String defValue) {
        Object v = values.get(key);
        return v == null ? defValue : (String) v;
    }

    @Override public boolean getBoolean(String key, boolean defValue) {
        Object v = values.get(key);
        return v == null ? defValue : (Boolean) v;
    }

    @Override public long getLong(String key, long defValue) {
        Object v = values.get(key);
        return v == null ? defValue : (Long) v;
    }

    boolean contains(String key) { return values.containsKey(key); }

    @Override public Editor edit() {
        return new Editor() {
            private final Map<String, Object> staged = new HashMap<String, Object>();
            private final Set<String> removed = new HashSet<String>();

            @Override public Editor putString(String key, String value) {
                if (value == null) return remove(key);
                staged.put(key, value); removed.remove(key); return this;
            }
            @Override public Editor putBoolean(String key, boolean value) {
                staged.put(key, value); removed.remove(key); return this;
            }
            @Override public Editor putLong(String key, long value) {
                staged.put(key, value); removed.remove(key); return this;
            }
            @Override public Editor remove(String key) {
                staged.remove(key); removed.add(key); return this;
            }
            @Override public void apply() { flush(); }
            @Override public boolean commit() { flush(); return true; }
            private void flush() {
                for (String k : removed) values.remove(k);
                values.putAll(staged);
            }
        };
    }
}
