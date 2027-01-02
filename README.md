# Foto do složky

Android aplikace: živý náhled kamery, každé klepnutí na spoušť (nebo tlačítko hlasitosti) uloží fotku nebo video rovnou do vybrané složky – bez potvrzování.

## Funkce
- **Režimy PRO · NOC · FOTO · PORTRÉT · VIDEO · PANORAMA** – NOC a rozmazání pozadí v Portrétu přes rozšíření telefonu (kde je podporuje), jinak Portrét softwarově (ML Kit); PRO = ruční ISO, čas, ostření, vyvážení bílé
- **Video** MP4 se zvukem, volba 24/30/60 fps a stabilizace podle telefonu, plynulý zoom při nahrávání
- **Spoušť** – podržení = rychlé video nebo sériové snímky, samospoušť 2/5/10 s, HDR (kde je podporováno)
- **Zoom** – roztažením prstů, tlačítky 0,6× / 1× / 2× / 3× / 5× / 10× (podle čoček telefonu), podržením tlačítka posuvník
- **Ostření a expozice** – ťuknutím do obrazu zaostří a změří světlo (jen uvnitř obrazu), posuvník ☀ upraví jas, podržením zámek AE/AF
- **Obličeje** – průběžné ostření a měření světla na obličej (rozpoznání v kameře telefonu), ťuknutím výběr jiného
- **Portrét** – efekty Rozostření, Barevný bod, High-key, Low-key, Barevné pozadí; intenzita rozmazání, pokud ji telefon umí
- **Panorama** – pomalým otáčením telefonu do strany, skládá se z náhledu kamery
- **Filtry a barvy** – hotové filtry, teplota, kontrast a sytost s živým náhledem
- **Skenování dokumentů** – vyrovnání okrajů, uložení jako PDF nebo fotky (Služby Google Play); dokument v záběru se pozná sám a nabídne se sken; **QR kódy** přímo v náhledu
- **Koš** – Smazat v galerii přesune soubor do skryté složky `.kos` uvnitř složky s fotkami; 30 dní jde obnovit, pak se odstraní sám. Odstranit maže natrvalo
- **Přesunout sem** – opravdový přesun fotek, videí a PDF z jiných složek telefonu se zachovaným datem (Android 11+, přístup ke všem souborům)
- **Posuvná a rychlá spoušť**, časovač s 1–7 fotkami, focení při nahrávání videa, ztmavení displeje při nahrávání
- **Blesk** vyp / auto / zap, **Světlo** (svítilna i při videu)
- **Poměr stran** 4:3 / 16:9, **mřížka** třetin, **vodováha**, **přední / zadní** kamera
- **Odesílání na server** – víc serverových profilů (SMB / FTP / FTPS / SFTP), Nastavení → Servery…; vše se ukládá do složky v telefonu, na server se odesílá jen ručně: ⇪ Odeslat otevře seznam neodeslaných souborů (odeslat / zrušit jednotlivě nebo vše, volitelně jen přes Wi-Fi a odstranění z telefonu po odeslání; při chybě přihlášení se nic neopakuje)
- **Fotky / K odeslání** – mřížka náhledů neodeslaných fotek a videí (bez serveru všech ve složce), prohlížení přes celou obrazovku se švihnutím a přiblížením, mazání z telefonu, hromadný výběr, odeslání vybraných
- **Podrobnosti fotky** – švihnutím nahoru: datum, rozměry, údaje snímku, mapa (© přispěvatelé OpenStreetMap), otevření v Google Mapách; úprava názvu, data a polohy bez změny obrazu
- **Nastavení**: složka, podsložka (i podle data), začátky názvů, rozlišení fotek, kvalita JPEG, kvalita videa (4K / Full HD / HD / SD), zvuk, vibrace

APK sestavuje GitHub Actions (`.github/workflows/build.yml`) a zveřejní ho v Releases jako `latest` → `FotoDoSlozky.apk`.
