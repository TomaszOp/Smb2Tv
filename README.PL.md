# SMB2TV

[English version](README.md) · [Jak jest zbudowana](SOURCE.PL.md)

Prosta aplikacja na Android TV do przegrywania plików na telewizor przez sieć domową, bez pendrive'a. Otwórz aplikację
na telewizorze i wyślij pliki z komputera albo telefonu. Trafią do katalogu **Download** na telewizorze.

<p align="center">
  <img src="docs/transfer.PL.svg" width="640" alt="Telefon i komputer wysyłają pliki przez sieć domową do katalogu Download na Android TV">
</p>

## Co robi

- Udostępnia katalog **Download** na dwa sposoby jednocześnie:
  - jako **folder sieciowy** (Samba/SMB), dla komputerów i menedżerów plików,
  - jako **stronę WWW**, dla każdego urządzenia z przeglądarką.
- Pokazuje na ekranie telewizora wszystko, co potrzebne: adresy, gotowe polecenie dla Windows i **kod QR**, który
  otwiera stronę na telefonie.
- Pokazuje wolne miejsce oraz nazwę, ilość przegranych danych i prędkość bieżącego kopiowania.
- Nie wymaga loginu ani hasła.
- Kopiuje pliki większe niż 4 GB, jeśli pozwala na to pamięć telewizora.
- Nie pozwala zgasnąć ekranowi, gdy jest otwarta, i pyta przed zamknięciem, jeśli trwa kopiowanie.
- Mówi po polsku, angielsku, niemiecku, francusku, hiszpańsku i czesku. Aplikacja używa języka telewizora, a strona WWW języka przeglądarki.

### Strona WWW

- Przeglądanie katalogów i zakładanie nowych.
- Wysyłanie wielu plików naraz, także przez przeciągnięcie, z paskiem postępu. Przed zastąpieniem pliku strona pyta.
- Pobieranie plików z telewizora.
- Kasowanie plików. Katalogów nie da się skasować ze strony.

## Jak używać

1. Otwórz SMB2TV na telewizorze i zezwól na dostęp do plików.
2. Połącz się z innego urządzenia w tej samej sieci. `ADRES` to numer widoczny na ekranie telewizora.
   Jeśli port 8080 zajmuje już inna aplikacja na telewizorze, strona WWW bierze pierwszy wolny port od 8081 do 8090,
   więc przepisz cały adres z ekranu albo zeskanuj kod QR.

| Skąd | Co zrobić |
|---|---|
| Telefon | Zeskanuj kod QR albo otwórz `http://ADRES:8080/` |
| Dowolny komputer | Otwórz w przeglądarce `http://ADRES:8080/` |
| Linux (Thunar, Nautilus) | Wpisz w pasku adresu `smb://ADRES:4450/Download`, w razie pytania wybierz dostęp anonimowy |
| Windows 11 24H2 lub nowszy | W wierszu polecenia: `net use Z: \\ADRES\Download /tcpport:4450 /user:tv tv` |
| Menedżer plików w telefonie | Serwer ADRES, port 4450, udział Download, gość |

3. Nie zamykaj aplikacji, dopóki pliki się nie skopiują. Wyjście z niej kończy udostępnianie.

Starszy Windows używa dla SMB tylko portu 445, którego Android nie daje zwykłym aplikacjom. Zostaje strona WWW.

Folder sieciowy zawsze używa portu 4450. Jeśli zajęła go inna aplikacja, ekran o tym informuje, a strona WWW działa
dalej.

## Bezpieczeństwo

- **Nie ma hasła.** Gdy aplikacja jest otwarta, każdy w tej samej sieci może czytać, zmieniać i kasować pliki
  w katalogu Download. Używaj jej tylko w sieci, której ufasz.
- **Przesyłanie nie jest szyfrowane.** Inni w tej samej sieci mogą podejrzeć kopiowane pliki.
- Połączenia są przyjmowane tylko z sieci lokalnej i tylko wtedy, gdy aplikacja jest na ekranie.
- Udostępniony jest wyłącznie katalog Download; nic poza nim nie jest dostępne.
- Konto `tv` z hasłem `tv` nie jest zabezpieczeniem. Windows 11 potrafi odrzucić dostęp bez hasła, więc do połączenia
  potrzebuje jakiegoś.

## Wymagania

Android TV lub Google TV z Androidem 5.0 lub nowszym, połączony z siecią domową przez Wi-Fi albo kablem.

Aplikacja nie jest przeznaczona do Google Play: celowo jest ustawiona na Androida 10 (`targetSdk 29`), bo nowsze
ustawienie wymaga „dostępu do wszystkich plików”, którego na wielu telewizorach nie da się włączyć.

## Dodawanie języka

Wszystkie teksty aplikacji i strony WWW są w jednym pliku. Skopiuj `app/src/main/res/values/strings.xml` do
`app/src/main/res/values-xx/strings.xml` (na przykład `values-it`), usuń linię `app_name`, przetłumacz teksty i wpisz
w `language` kod języka. Kodu nie trzeba zmieniać. Dla języków bez tłumaczenia używany jest angielski.

## Budowanie

JDK 17 lub nowszy i Android SDK 36:

    ./gradlew testDebugUnitTest lintRelease assembleRelease

Wynik to `app/build/outputs/apk/release/app-release-unsigned.apk`. Podpisz go własnym kluczem (`apksigner`).

Serwery SMB i WWW (`pl.smb2tv.core`) to czysta Java bez bibliotek. `DevServer`, w testach, uruchamia oba na zwykłym
komputerze.

## Zastrzeżenie

To projekt hobbystyczny, zrobiony na własny użytek i udostępniany za darmo. Jest dostarczany „tak jak jest”, bez żadnej
gwarancji. Używasz go na własne ryzyko: w zakresie dozwolonym przez prawo autor nie odpowiada za szkody, w tym za utratę
lub uszkodzenie plików. Miej kopie ważnych plików i pamiętaj, że aplikacja nie ma hasła.

Projekt jest niezależny. Nie jest powiązany z Google, Microsoft, projektem Samba ani żadną inną firmą i nie jest przez
nie wspierany. Android TV i Google TV są znakami towarowymi Google LLC. QR Code jest zastrzeżonym znakiem towarowym
DENSO WAVE INCORPORATED. Pozostałe nazwy należą do ich właścicieli i służą tylko do opisania zgodności.

## Licencja

[MIT](LICENSE), © 2026 tomaszop. Informacje o cudzym kodzie: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
