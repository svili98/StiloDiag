# VehicleDiag

Android aplikacija (Kotlin, Compose) za WiFi ELM327. Srpski i engleski, više vozila. Prvi cilj: P0046 na Fiat Stilo 1.9 JTD 115 KS.
(English: an Android OBD-II app for WiFi ELM327 adapters, in Serbian and English, for several vehicles.)
Podaci daju tragove; uzrok se potvrđuje fizičkim merenjem.

- **Veza**: povezivanje, demo bez auta, izveštaj o tome šta ECU podržava
- **Greške**: sačuvane, pending, freeze frame, brisanje (prvo čuva izveštaj)
- **Praćenje**: grafikoni poslednjih 60 s, snimanje u CSV i sa ugašenim ekranom
- **Logovi**: deljenje i čuvanje na telefon

Jedina komanda koja nešto menja u autu je OBD Mode 04 (brisanje grešaka). Sve ostale
su ograničene na čitanje u `Elm.kt`. Ništa se ne otključava. VIN se čita samo uz „Pročitaj sve iz ECU-a“ i ne ide u dnevnik.

## Vozila

Vozilo se očita jednom (`Vehicle.kt`) i posle se koristi zapamćeno, uz proveru da je to isto vozilo. Ponovno čitanje je ručno, uz potvrdu.

## Veza

Adresa adaptera se traži sama (`AdapterSearch.kt`): poslednja koja je radila, ruter WiFi mreže i nekoliko čestih adresa,
samo u podmreži tog WiFi-ja i samo na portu 35000. Samo utičnice aplikacije idu preko WiFi-ja adaptera; ostatak telefona
koristi svoju podrazumevanu mrežu. Na Androidu 10+ aplikacija može sama da zatraži WiFi adaptera kao lokalnu mrežu (`AdapterNetwork.kt`).

Kad WiFi deo adaptera stane usred dugog odgovora, otvara se samo nova TCP veza. ELM327 se ne resetuje, pa ECU zadržava sesiju
i ne čeka se 5 s na novu (`Elm.kt`, `reopened`). U dnevniku tada stoji kako su delovi odgovora stigli.

## Parametri

Prati se sve što ECU daje: tabela u `Sensors.kt`, a nepoznati PID-ovi kao sirovi bajtovi. Najvažniji se čitaju u svakom krugu.
„Pročitaj sve iz ECU-a“ čuva ceo OBD i KWP2000 identifikaciju (1A), listu grešaka (18, 17) i blokove (21). Samo čitanje,
bez otvaranja dijagnostičke sesije. Memorija (23) se samo proba, bez otključavanja i sa ugašenim motorom.

Na ECU-u čiji su blokovi poznati (softver 1037371889, Stilo 1.9 JTD 115) blok A1 daje zadati i stvarni pritisak i rad solenoida.
Koristi se samo ako se pri povezivanju slaže sa standardnim OBD vrednostima.

## Log

Redovi sa `#` su zaglavlje. Svaki red podataka je jedno očitavanje, jer adapter čita vrednosti jednu po jednu:

`time,elapsed_ms,kind,pid,name,value,unit,raw` (`kind` je `data`, `miss` kad nema odgovora, ili `event`)

Pritisci su u logu i izveštaju uvek u kPa. Na ekranu se bira kPa, bar ili oba (Praćenje, Parametri).

## Dnevnik

Aplikacija stalno vodi dnevnik (povezivanje, komande, greške, pad aplikacije), najviše oko 4 MB.
Šalje se dugmetom na kartici Veza.

## Build

    gradlew assembleDebug testDebugUnitTest

Jezgro bez Android zavisnosti je u `obd/`, testovi u `app/src/test`.
