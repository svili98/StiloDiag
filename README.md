# StiloDiag

Android aplikacija (Kotlin, Compose) za WiFi ELM327. Prvi cilj: P0046 na Fiat Stilo 1.9 JTD 115 KS.
Podaci daju tragove; uzrok se potvrđuje fizičkim merenjem.

- **Veza**: povezivanje, demo bez auta, izveštaj o tome šta ECU podržava
- **Greške**: sačuvane, pending, freeze frame, brisanje (prvo čuva izveštaj)
- **Praćenje**: grafikoni poslednjih 60 s, snimanje u CSV i sa ugašenim ekranom
- **Logovi**: deljenje i čuvanje na telefon

Jedina komanda koja nešto menja u autu je OBD Mode 04 (brisanje grešaka). Sve ostale
su ograničene na čitanje u `Elm.kt`. VIN se ne traži.

## Veza

Adresa adaptera se traži sama (`AdapterSearch.kt`): poslednja koja je radila, ruter WiFi mreže i nekoliko čestih adresa,
samo u podmreži tog WiFi-ja i samo na portu 35000. Samo utičnice aplikacije idu preko WiFi-ja adaptera; ostatak telefona
koristi svoju podrazumevanu mrežu. Na Androidu 10+ aplikacija može sama da zatraži WiFi adaptera kao lokalnu mrežu (`AdapterNetwork.kt`).

## Parametri

Prati se sve što ECU daje: tabela u `Sensors.kt`, a nepoznati PID-ovi kao sirovi bajtovi. Najvažniji se čitaju u svakom krugu.
„Ispitaj Fiat podatke“ čita KWP2000 blokove (servis 21) radi otkrivanja zadatog pritiska i položaja aktuatora. Samo čitanje,
bez otvaranja dijagnostičke sesije; VIN se u zapisu prikriva.

Na ECU-u čiji su blokovi poznati (softver 1037371889, Stilo 1.9 JTD 115) blok A1 daje zadati i stvarni pritisak i rad solenoida.
Koristi se samo ako se pri povezivanju slaže sa standardnim OBD vrednostima.

## Log

Redovi sa `#` su zaglavlje. Svaki red podataka je jedno očitavanje, jer adapter čita vrednosti jednu po jednu:

`time,elapsed_ms,kind,pid,name,value,unit,raw` (`kind` je `data`, `miss` kad nema odgovora, ili `event`)

## Dnevnik

Aplikacija stalno vodi dnevnik (povezivanje, komande, greške, pad aplikacije), najviše oko 4 MB.
Šalje se dugmetom na kartici Veza.

## Build

    gradlew assembleDebug testDebugUnitTest

Jezgro bez Android zavisnosti je u `obd/`, testovi u `app/src/test`.
