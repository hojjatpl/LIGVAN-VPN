package android.content.res;

import java.util.Locale;

public class Resources {
    private final Configuration configuration;
    public Resources(Locale locale) { configuration = new Configuration(locale); }
    public Configuration getConfiguration() { return configuration; }
}
