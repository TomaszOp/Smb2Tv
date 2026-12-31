package pl.smb2tv.core;

/** Dopasowanie nazw do wzorców Windows, razem ze starymi znakami DOS ({@code < > "}). */
final class Wildcard {
    private Wildcard() {}

    static boolean matches(String pattern, String name) {
        if (pattern.equals("*") || pattern.equals("*.*")) return true;
        int p = 0;
        int n = 0;
        int star = -1;
        int mark = 0;
        while (n < name.length()) {
            char c = p < pattern.length() ? pattern.charAt(p) : 0;
            if (c == '*' || c == '<') {
                star = p++;
                mark = n;
            } else if (p < pattern.length() && (c == '?' || c == '>' || same(c == '"' ? '.' : c, name.charAt(n)))) {
                p++;
                n++;
            } else if (star >= 0) {
                p = star + 1;
                n = ++mark;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && "*<>\"".indexOf(pattern.charAt(p)) >= 0) p++;
        return p == pattern.length();
    }

    private static boolean same(char a, char b) {
        return Character.toUpperCase(a) == Character.toUpperCase(b);
    }
}
