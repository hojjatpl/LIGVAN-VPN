package android.content.res;

import android.os.LocaleList;
import java.util.Locale;

public class Configuration {
    public Locale locale;
    public Configuration(Locale locale) { this.locale = locale; }
    public LocaleList getLocales() { return new LocaleList(locale); }
}
