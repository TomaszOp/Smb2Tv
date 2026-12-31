package pl.smb2tv.core;

import java.util.List;
import java.util.Map;

/** Teksty strony WWW. Osobny interfejs, bo pochodzą z zasobów Androida, a ten pakiet Androida nie zna. */
public interface WebTexts {
    /**
     * Wywoływane z wątków serwera.
     *
     * @param languages języki przeglądarki od najbardziej pożądanego, np. "pl-PL", "en"
     * @return teksty w pierwszym znanym języku, a gdy żadnego nie znamy, po angielsku; "language" to kod języka
     */
    Map<String, String> forLanguages(List<String> languages);
}
