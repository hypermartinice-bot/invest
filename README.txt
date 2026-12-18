TomInvest - Einbauen
====================
1. Auf https://fabricmc.net/develop eine Vorlage erzeugen:
   Minecraft 1.21.11, Mappings: MOJANG (nicht Yarn!), Mod-Name TomInvest, Package de.tommod.invest.
2. Die Vorlage entpacken und in IntelliJ/Konsole oeffnen.
3. In der Vorlage die Beispiel-Java-Dateien loeschen (src/main/java/..., src/client/java/... falls vorhanden).
4. Aus diesem Ordner kopieren:
     src/main/java/de/tommod/invest/TomInvest.java  ->  dasselbe in der Vorlage
     src/main/resources/fabric.mod.json              ->  ersetzt die der Vorlage
   (Falls die Vorlage "split sources" nutzt, liegt TomInvest.java in src/client/java/... und fabric.mod.json ebenfalls ersetzen.)
5. gradlew build   -> build/libs/tominvest-*.jar in den mods-Ordner (neben TomMod und Fabric API).
6. Einmal Minecraft starten, dann .minecraft/config/tominvest.json oeffnen und E-Mail + Passwort von Supabase eintragen.

Befehle (nur MrTom787, nur auf hugosmp.net)
  /tominvest test ah totem     -> oeffnet /ah totem, liest Preis, schreibt config/tominvest-dump.txt
  /tominvest test order totem  -> dasselbe fuer /order
  /tominvest start             -> laeuft alle 15 Minuten (Zahl in tominvest.json)
  /tominvest stop | status | reload
