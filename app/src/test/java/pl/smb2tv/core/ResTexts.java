package pl.smb2tv.core;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Te same teksty co w aplikacji, czytane na zwykłym komputerze prosto z plików strings.xml. */
final class ResTexts implements WebTexts {
    private final File res;

    ResTexts(File res) {
        this.res = res;
    }

    @Override
    public Map<String, String> forLanguages(List<String> languages) {
        for (String tag : languages) {
            String language = tag.split("-")[0];
            if (language.equals("en")) break;
            File f = new File(res, "values-" + language + "/strings.xml");
            if (language.matches("[a-z]{2,3}") && f.isFile()) return read(f);
        }
        return read(new File(res, "values/strings.xml"));
    }

    static Map<String, String> read(File f) {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            NodeList all = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f).getElementsByTagName("string");
            for (int i = 0; i < all.getLength(); i++) {
                Element e = (Element) all.item(i);
                String name = e.getAttribute("name");
                if (name.equals("language")) m.put(name, e.getTextContent());
                if (name.startsWith("web_")) m.put(name.substring(4), e.getTextContent());
            }
        } catch (Exception e) {
            throw new IllegalStateException(f.getPath(), e);
        }
        return m;
    }
}
