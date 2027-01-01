package android.content;

import android.content.res.Resources;
import java.io.File;
import java.util.Locale;

/** Test-only stub with settable fields; not an Android implementation. */
public class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String CONNECTIVITY_SERVICE = "connectivity";

    public SharedPreferences prefs;
    public File filesDir = new File(System.getProperty("java.io.tmpdir"));
    public Locale locale = Locale.ENGLISH;
    public Object systemService;

    public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    public Resources getResources() { return new Resources(locale); }
    public File getFilesDir() { return filesDir; }
    public Context getApplicationContext() { return this; }
    public Object getSystemService(String name) { return systemService; }
}
