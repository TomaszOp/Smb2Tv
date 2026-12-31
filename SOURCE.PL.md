# SMB2TV: jak jest zbudowana

[English version](SOURCE.md) · [Co robi aplikacja](README.PL.md)

To kompendium techniczne SMB2TV: zasada działania, moduły, wszystkie pliki i powody mniej oczywistych decyzji.
Komentarze w kodzie są po polsku.

## 1. W skrócie

- Jedna aplikacja na Androida, jeden ekran, jeden moduł Gradle (`app`), zwykła Java 8, **bez bibliotek** (JUnit tylko
  w testach).
- W procesie aplikacji działają dwa serwery napisane od zera: **SMB2** na porcie 4450 i **HTTP** na porcie 8080
  (albo pierwszym wolnym do 8090). Oba
  udostępniają ten sam katalog, Download.
- Nie ma usługi Androida. Serwery działają tak długo, jak widoczny jest ekran.
- Kod ma dwa pakiety, a zależność idzie w jedną stronę:

```
pl.smb2tv.tv     ekran, zgoda na pliki, zasoby Androida       (wymaga Androida)
      |  używa
      v
pl.smb2tv.core   serwery SMB i WWW, kod QR, kontrola ścieżek  (czysta Java, bez klas Androida)
```

Ponieważ `core` nie zna Androida, oba serwery można uruchomić i sprawdzić na zwykłym komputerze (`DevServer`).

`core` odzywa się do aplikacji przez dwa małe interfejsy: `TransferListener` (przesłane bajty, zmieniony plik)
i `WebTexts` (przetłumaczone teksty strony WWW).

| Ustawienie | Wartość |
|---|---|
| Id aplikacji, namespace | `pl.smb2tv.tv` |
| `minSdk` / `targetSdk` / `compileSdk` | 21 / 29 / 36 |
| Porty | SMB 4450, WWW 8080–8090, pierwszy wolny (`MainActivity`) |
| Nazwa udziału | `Download` |
| Gradle / wtyczka Androida | 8.14.3 / 8.13.2 |

## 2. Zasada działania

### Życie aplikacji

1. `onCreate` blokuje wygaszanie ekranu, przygotowuje blokadę Wi-Fi i prosi o zgodę na pliki, jeśli jej brakuje.
2. `onStart` włącza blokadę Wi-Fi i uruchamia oba serwery w jednym wątku w tle (`WORKER`), więc uruchamianie
   i zatrzymywanie nigdy się nie nakładają. Wątek jest wspólny dla kolejnych otwarć ekranu, żeby poprzednie zwolniło
   porty, zanim następne po nie sięgnie. Serwery startują niezależnie: jeden może działać bez drugiego. W razie potrzeby zakłada też katalog Download i sprawdza możliwość zapisu,
   naprawdę tworząc plik, bo `File.canWrite()` bywa na Androidzie zbyt optymistyczne.
3. Co sekundę `tick` odświeża stan, adres, wolne miejsce i postęp kopiowania. Jeśli któryś serwer nie
   wystartował albo do Download nie dało się jeszcze zapisywać, bo pamięć telewizora się montowała, próbuje ponownie.
   W miejscu adresu, który nie działa, ekran pokazuje zajęty port (`port_busy`).
4. `onStop`, a przy zamykaniu już `onPause`, zatrzymuje serwery i zamyka wszystkie połączenia.
5. Wstecz zamyka aplikację. Jeśli w ostatnich 3 sekundach płynęły dane, najpierw pyta, z zaznaczonym Anuluj.

### Wątki

| Wątek | Zadanie |
|---|---|
| główny | ekran |
| `WORKER` (jeden) | uruchamianie i zatrzymywanie serwerów, dotykanie dysku |
| `smb-accept`, `web-accept` | czekanie na połączenia |
| `smb-client` (do 24) | po jednym na połączenie SMB, polecenia wykonywane po kolei |
| `web-client` (do 16) | po jednym na żądanie HTTP |

Gdy łączy się 25. klient SMB, zamykane jest połączenie milczące najdłużej, bo telefony często znikają z sieci bez
rozłączenia. Serwer WWW zamiast tego każe następnemu klientowi poczekać na wolne miejsce.

### Droga żądania SMB

1. `SmbServer` przyjmuje połączenie i odrzuca adresy spoza sieci lokalnej (`LocalNet`).
2. `SmbConnection.run` czyta 4 bajty długości i pakiet; `frame` dzieli żądania złożone na pojedyncze polecenia.
3. `one` obsługuje jedno polecenie: kredyty, sesję, podpis, nagłówek odpowiedzi. Potem `dispatch` wywołuje właściwą
   metodę.
4. Niepowodzenie to `SmbError` z kodem NTSTATUS. Zamienia się w odpowiedź z błędem, a połączenie trwa dalej. Uszkodzony
   pakiet kończy tylko to jedno połączenie.
5. Odpowiedź jest w razie potrzeby podpisywana i wysyłana.

Typowa sesja: `NEGOTIATE` → `SESSION_SETUP` (dwa razy) → `TREE_CONNECT` → `CREATE` → `READ`/`WRITE` → `CLOSE`.

### Wybór portu strony WWW

Na części telewizorów port 8080 zajmuje inny program albo system go przekierowuje. Dlatego
`WebServer.start(first, last, addresses)` próbuje portów po kolei. Po otwarciu portu łączy się sam ze sobą, pod 127.0.0.1
i adresem telewizora, i pyta o `/api/id`. W odpowiedzi musi być losowy identyfikator tego serwera. Jeśli odpowiada ktoś
inny (`foreignAt`), port jest porzucany i próbowany jest następny. Sam brak odpowiedzi nie jest dowodem. SMB nie szuka
innego portu: zawsze używa 4450.

### Droga żądania WWW

1. `WebServer` przyjmuje połączenie (tylko z sieci lokalnej) i czyta nagłówki (`parse`).
2. `route` wybiera działanie. Każda odpowiedź kończy połączenie.

| Żądanie | Działanie |
|---|---|
| `GET /` | strona z tekstami w języku przeglądarki |
| `GET /api/id` | losowy identyfikator działającego serwera, do sprawdzenia portu |
| `GET /api/list/ŚCIEŻKA` | zawartość katalogu w JSON: `{"items":[{"n":nazwa,"d":czyKatalog,"s":rozmiar}],"free":bajty}` |
| `GET /files/ŚCIEŻKA` | pobranie pliku |
| `PUT /files/ŚCIEŻKA` | wysłanie; `X-Overwrite: 1` pozwala zastąpić plik, `X-Mtime` ustawia jego czas w ms |
| `DELETE /files/ŚCIEŻKA` | skasowanie pliku (nigdy katalogu) |
| `POST /api/mkdir/ŚCIEŻKA` | założenie katalogu |

`PUT`, `DELETE` i `POST` wymagają nagłówka `X-SMB2TV: 1`. Błędy to same kody HTTP: 403 brak dostępu, 404 nie znaleziono,
409 nazwa zajęta, 411 brak długości, 413 plik za duży dla dysku, 507 brak miejsca. Na zdania zamienia je strona.

## 3. Serwer SMB szczegółowo

**Dialekty.** SMB 2.0.2 i 2.1. SMB1 jest rozpoznawany tylko wtedy, gdy klient od niego zaczyna, żeby zapytać o SMB2.
SMB 3 i szyfrowania nie ma. Największy pojedynczy odczyt lub zapis to 1 MB w 2.1 i 64 KB w 2.0.2.

**Polecenia.** Negotiate, session setup, logoff, tree connect/disconnect, create, close, flush, read, write, ioctl, echo,
query directory, query info, set info. `LOCK` zawsze się udaje, choć niczego nie blokuje, bo odmowa psuje programy, które
blokują plik tylko z ostrożności. `CHANGE_NOTIFY` jest odrzucane, więc klient sam nie zauważy zmian i trzeba odświeżyć
widok.

**Logowanie** (`NtlmAuth`). Wchodzi każdy: anonimowo albo z dowolną nazwą jako gość. Sprawdzane jest tylko konto `tv`
z hasłem `tv` (NTLMv2). Istnieje dlatego, że Windows 11 potrafi odrzucić gościa i wymagać podpisanych pakietów, a klucz
do podpisu musi pochodzić z hasła. Podpis to HMAC-SHA256.

**Lista udziałów** (`SrvSvc`). Komputer, który pyta, co jest udostępnione, otwiera potok `srvsvc` w `IPC$`. Aplikacja
odpowiada tylko na dwa potrzebne do tego wywołania: listę udziałów i podstawowe dane serwera.

**Pliki** (`OpenFile`). Co warto wiedzieć przed zmianą tego kodu:

- *Zapowiedziany rozmiar.* Windows ustawia pełny rozmiar przed wysłaniem danych. Na FAT oznaczałoby to wypełnianie
  gigabajtów zerami i przekroczenie limitu czasu Windows, dlatego rozmiar jest zapamiętany i ustawiany przy zamknięciu.
- *Przerwane kopiowanie.* Po zerwaniu połączenia plik zostaje krótszy i nie udaje kompletnego.
- *Czas.* Czas ustawiony przez klienta jest wpisywany ponownie przy zamknięciu, bo późniejsze zapisy by go zmieniły.
- *Zmiana nazwy.* Zmiana nazwy katalogu poprawia ścieżki wszystkich otwartych w nim plików, we wszystkich połączeniach
  (`SmbServer.renamed`).
- *Wielkość liter.* Windows jej nie rozróżnia, a część dysków tak, więc `Fs` szuka pasującej nazwy.
- *Nazwa systemu plików.* Serwer podaje `NTFS`, bo część programów Windows sprawdza ją przed kopiowaniem ponad 4 GB.

## 4. Serwer WWW szczegółowo

- To minimalny serwer HTTP/1.1: jedno żądanie na połączenie, bez wysyłania w kawałkach (chunked) i bez pobierania
  fragmentów (przerwane pobieranie zaczyna się od początku).
- Wysyłany plik trafia do ukrytego `.upload-….part` i dostaje właściwą nazwę dopiero, gdy jest cały. Przerwany jest
  kasowany.
- Pliki płyną w porcjach po 256 KB, więc ich rozmiar nie wpływa na zużycie pamięci.
- Strona to jeden plik, `web.html`, z własnym CSS i JavaScriptem; niczego nie ładuje z internetu. Otwarty katalog jest
  zapisany w adresie po `#`, więc działa przycisk Wstecz. Pliki wysyłane są po jednym. Nazwy zaczynające się od kropki
  są ukryte.

## 5. Bezpieczeństwo

Hasła nie ma celowo. Co jest chronione:

| Zagrożenie | Ochrona | Gdzie |
|---|---|---|
| Dostęp z internetu | tylko adresy prywatne, lokalne dla łącza lub z tej samej podsieci | `LocalNet` |
| Wyjście poza Download przez `..` lub dowiązanie | ścieżka sprawdzana po rozwinięciu dowiązań; dowiązanie do nieistniejącego pliku jest odrzucane | `Fs.resolve` |
| Obca strona wysyłająca polecenia przez przeglądarkę użytkownika | sprawdzenie `Origin`, wymagany nagłówek `X-SMB2TV`, `Cross-Origin-Resource-Policy` | `WebServer.parse`, `requireOwnPage`, `head` |
| Obca domena skierowana na telewizor (DNS rebinding) | `Host` musi być adresem IP albo `localhost` | `WebServer.HOST` |
| Skrypt ukryty w nazwie pliku | nazwy są wstawiane jako tekst, nigdy jako HTML; `<` w tekstach jest zamieniane | `web.html`, `WebServer.quote` |
| Za duże lub uszkodzone pakiety | limity wielkości pakietów, łącznej odpowiedzi i nagłówków oraz liczby sesji | `SmbConnection`, `WebServer` |
| Zużycie całej pamięci lub uchwytów plików | najwyżej 256 otwartych plików na połączenie i 512 łącznie, 100 000 nazw w niedokończonych listach katalogów; brak pamięci kończy jedno połączenie, a nie aplikację | `SmbServer`, `SmbConnection`, `WebServer` |

Czego nie chroni: inni w tej samej sieci mogą czytać, zmieniać i kasować pliki albo zapełnić pamięć
telewizora, a przesyłanie nie jest szyfrowane.

## 6. Języki

Wszystkie teksty są w `app/src/main/res/values*/strings.xml`: angielski w `values`, pozostałe w `values-xx`
(`cs`, `de`, `es`, `fr`, `pl`).

- **Aplikacja** używa języka telewizora. Plik wybiera sam Android.
- **Strona WWW** używa języka przeglądarki. `WebServer` czyta `Accept-Language`, `MainActivity.webTexts` otwiera zasoby
  w pierwszym znanym języku, a serwer wstawia je do strony jako JSON w miejsce `/*TEXTS*/{}`.
- Tekst `language` zawiera kod języka swojego pliku. Po nim kod odróżnia prawdziwe tłumaczenie od zastępczego
  angielskiego.
- Teksty o nazwach `web_…` należą do strony, która zna je bez przedrostka: `web_send` to `T.send`.

Nowy język: jeden nowy `strings.xml` (zob. [README](README.PL.md#dodawanie-języka)). Nowy tekst na stronie: dodaj `web_…`
do każdego `strings.xml`, dopisz go do `WEB_TEXTS` w `MainActivity` i użyj w `web.html`. Brak tłumaczenia wykryją lint
i test jednostkowy.

## 7. Pliki

### Projekt

| Plik | Rola |
|---|---|
| `settings.gradle`, `build.gradle` | nazwa projektu, repozytoria, wersja wtyczki Androida |
| `app/build.gradle` | id aplikacji, wersje SDK i aplikacji, reguły lint |
| `gradle.properties`, `gradlew`, `gradlew.bat`, `gradle/wrapper/` | ustawienia i uruchamianie Gradle |
| `.gitignore`, `.gitattributes` | co nie trafia do repozytorium, końce linii |
| `README.md`, `README.PL.md` | opis dla użytkownika |
| `docs/transfer.svg`, `docs/transfer.PL.svg` | rysunek w plikach README |
| `SOURCE.md`, `SOURCE.PL.md` | ten dokument |
| `LICENSE` | licencja MIT |
| `THIRD-PARTY-NOTICES.md` | licencje cudzego kodu |

### `app/src/main/java/pl/smb2tv/tv`

| Plik | Rola |
|---|---|
| `MainActivity.java` | jedyny ekran: zgoda na pliki, uruchamianie i zatrzymywanie serwerów, adresy, kod QR, postęp, wybór tekstów strony WWW |

### `app/src/main/java/pl/smb2tv/core`

| Plik | Rola |
|---|---|
| `SmbServer.java` | port SMB, lista połączeń i otwartych plików |
| `SmbConnection.java` | jeden klient SMB: wszystkie polecenia SMB2, podpisy, kredyty. Największy plik |
| `NtlmAuth.java` | logowanie NTLM, samo lub opakowane w SPNEGO |
| `Crypto.java` | MD4, RC4, MD5, HMAC dla NTLM; dwóch pierwszych często brakuje w systemie |
| `SrvSvc.java` | odpowiada na pytanie „co jest tu udostępnione” |
| `OpenFile.java` | otwarty plik, katalog lub potok, z odłożonym rozmiarem i czasem |
| `Share.java` | nazwa i katalog udziału |
| `SmbError.java` | kody NTSTATUS i zamiana błędów systemu na te kody |
| `SmbTime.java` | przeliczanie czasu Windows w obie strony |
| `Wildcard.java` | dopasowanie nazw do wzorców, np. `*.mkv` |
| `Buf.java` | składanie i odczyt pakietów little-endian |
| `WebServer.java` | cały serwer HTTP |
| `WebTexts.java` | interfejs: teksty strony dla języków przeglądarki |
| `Fs.java` | zamiana ścieżki z sieci na plik, który nigdy nie leży poza udziałem |
| `LocalNet.java` | czy adres pochodzi z sieci lokalnej |
| `TransferListener.java` | interfejs: postęp i zmienione pliki |
| `Qr.java` | tworzenie kodu QR (jeden rozmiar, do 53 znaków) |

### Zasoby, `app/src/main`

| Plik | Rola |
|---|---|
| `AndroidManifest.xml` | uprawnienia, obecność na ekranie głównym telewizora, `requestLegacyExternalStorage` |
| `resources/pl/smb2tv/core/web.html` | strona WWW; zasób Javy, więc działa też bez Androida |
| `res/layout/main.xml` | układ ekranu |
| `res/values/strings.xml`, `res/values-xx/strings.xml` | teksty |
| `res/values/styles.xml` | kolory i style |
| `res/drawable/button.xml`, `button_text.xml` | wygląd przycisku, z widocznym zaznaczeniem dla pilota |
| `res/drawable-xhdpi/banner.png` | baner na ekranie głównym telewizora |
| `res/mipmap-xxhdpi/ic_launcher.png` | ikona |

### Testy, `app/src/test/java/pl/smb2tv/core`

| Plik | Rola |
|---|---|
| `CoreTest.java` | testy jednostkowe: kryptografia, ścieżki, wzorce, adresy lokalne, wybór portu WWW, odłożony rozmiar, komplet tłumaczeń |
| `DevServer.java` | uruchamia oba serwery na komputerze |
| `ResTexts.java` | teksty strony czytane prosto ze `strings.xml`, dla `DevServer` i testów |

## 8. Praca z kodem

Budowanie z testami i lintem:

    ./gradlew testDebugUnitTest lintRelease assembleRelease

`DevServer` przyjmuje port SMB, port WWW (gdy zajęty, próbuje 10 następnych i wypisuje użyty), katalog i opcjonalnie katalog `res` (domyślnie `app/src/main/res`):

    DevServer 4450 8080 /tmp/download

Potem na przykład `smbclient -p 4450 -N //127.0.0.1/Download` i `http://127.0.0.1:8080/`.

**Nowa wersja.** Podnieś `versionCode` i `versionName` w `app/build.gradle`, zbuduj i podpisz tym samym kluczem co
wcześniej. Android zainstaluje aktualizację tylko wtedy, gdy id i klucz są takie same, a `versionCode` nie jest niższy.
Klucza i haseł do niego nie ma w repozytorium.

**Zmiana portów lub nazwy udziału.** Stałe na początku `MainActivity`. Port poniżej 1024 nie zadziała bez roota.

## 9. Znane ograniczenia

- Port 445 jest niedostępny dla zwykłych aplikacji na Androidzie, więc Windows starszy niż 11 24H2 może użyć tylko
  strony WWW.
- `targetSdk` to celowo 29. Wystarcza wtedy zwykłe okienko zgody; nowszy wymaga „dostępu do wszystkich plików”, którego
  wiele telewizorów nie umie włączyć. Dlatego aplikacja nie nadaje się do Google Play.
- Na ekranie i w kodzie QR jest tylko adres IPv4.
- Nie ma SMB 3, szyfrowania, blokad plików i powiadomień o zmianach; strona WWW nie wznawia przerwanych transferów.
