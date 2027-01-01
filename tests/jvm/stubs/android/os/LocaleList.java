package android.os;

import java.util.Locale;

public class LocaleList {
    private final Locale locale;
    public LocaleList(Locale locale) { this.locale = locale; }
    public Locale get(int index) { return locale; }
}
