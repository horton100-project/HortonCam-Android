# Horton Cam – R8 szabályok
#
# Kódoptimalizálás KI: a 0.1.0-ban az R8 optimalizálása (osztályösszevonás/áthelyezés) miatt az app indításkor
# összeomlott (IllegalAccessError: kotlin.collections...). A zsugorítás és az átnevezés (obfuszkálás) bekapcsolva marad.
-dontoptimize

# Olvasható hibajelentések: sorszámok megmaradnak, a forrásfájl neve egységes.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Az app saját kódjában nincs reflexió és nincs szerializáció; az Activity-ket, a Service-t és a
# Compose-t az Android és a könyvtárak saját szabályai megtartják.
