# VoiceTyping Android — quraşdırma və istifadə

[Əsas README](../README.md)

[Ən son Android beta APK-sını endir](https://github.com/fadayat/voicetyping-android/releases/latest). Cari buraxılış v2.0.2-dir və test üçün debug imzalıdır.

VoiceTyping Android üçün səsli klaviaturadır. Gboard-u aktiv saxla. Diktə bitəndə mətn birbaşa yazdığın xanaya əlavə olunur.

Bu budaqda v3.1.1 namizədi hazırlanır. İctimai v2.0.2 beta və v3 buraxılış paketi telefonda ayrıca tətbiqlər kimi qurulur. V3 buraxılış paketinə keçəndə Gemini açarını yenidən daxil et, mikrofon icazəsini ver və yeni klaviaturanı aktivləşdir.

## İlkin sazlama

1. APK-ni quraşdır və VoiceTyping-i aç.
2. Öz Gemini API açarını daxil edib **Yadda saxla** düyməsinə bas.
3. **Mikrofon** icazəsini ver.
4. Tətbiqdən klaviatura ayarlarını aç.
5. **VoiceTyping səsli klaviatura** seçimini aktiv et. Gboard-u söndürmə.
6. Yazı sahəsini aç və Android-in klaviatura seçicisindən VoiceTyping-i seç.

API açarı APK-yə yazılmır. Açar cihazda Android Keystore ilə qorunur.

## İstifadə

1. Telegram, brauzer, qeyd tətbiqi və ya başqa tətbiqdə adi mətn xanasını seç.
2. Klaviatura seçicisindən VoiceTyping-i seç.
3. **Danış** düyməsinə toxun və danış.
4. Bitirdikdə **Dayandır** düyməsinə toxun.
5. Mətn aktiv xanaya yazılır. V2.0.2 beta əvvəlki klaviaturaya qayıdır. V3-də növbəti cümləni diktə edə, keçid düyməsi ilə Gboard-a qayıda və ya ayarlarda avtomatik qayıdışı aça bilərsən.

Avtomatik keçid alınmasa, **Gboard-a qayıt** düyməsinə bas və sistem siyahısından Gboard-u seç.

VoiceTyping parol xanalarında səs yazısını bloklayır. Tətbiq aktiv xananın mövcud mətnini oxumur.

Adi mətn xanasında klaviatura açılarkən Gemini bağlantısı əvvəlcədən hazırlana bilər. Standart ayarlarla yazı **Danış** düyməsinə toxunanda başlayır. V3-də avtomatik başlatmanı seçsən, klaviaturanı açmaqla da diktəyə başlaya bilərsən.

## Təhlükəsizlik dəyişikliyi

V2-dən bəri mətn Android-in standart klaviatura API-si ilə xanaya yazılır. V3 internet, mikrofon və səs yönləndirmə icazələrindən istifadə edir. Bluetooth qulaqlığının mikrofonunu seçsən, Android 12 və sonrakı versiyalarda yaxınlıqdakı cihazlara giriş icazəsi də istənir.

Bu dəyişiklik bank tətbiqlərinin risk kimi gördüyü əsas imkanları aradan qaldırır. Buna baxmayaraq, hər bank tətbiqinin qərarına zəmanət vermək mümkün deyil. Cari APK debug imzalı və sideload edilmiş build-dir. Play Protect-i söndürmə. Tam istehsal etibarı üçün stabil release imzası və təsdiqlənmiş paylama kanalı lazımdır.

## Problem həlli

- **VoiceTyping siyahıda yoxdur:** Android ayarlarında klaviaturanı aktiv et.
- **Mikrofon başlamır:** VoiceTyping üçün mikrofon icazəsini yoxla.
- **Mətn yazılmır:** Adi, redaktə edilə bilən xana seç. Parol xanaları qəsdən bloklanır.
- **Gboard-a qayıtmır:** VoiceTyping-də **Gboard-a qayıt** düyməsinə bas və siyahıdan Gboard-u seç.
- **Limit xətası:** Gemini hesabının kvotasını yoxla.

## Məxfilik

Səs transkripsiya üçün birbaşa Google Gemini API-yə göndərilir. Xəta baş verəndə v3 son yazını eyni xanada təkrar cəhd üçün operativ yaddaşda saxlayır. Xana dəyişəndə və ya klaviaturanı bağlayanda həmin yazı silinir. Aylıq istifadə sayğacı diktələrin sayını və müddətini cihazda saxlayır. [Məxfilik məlumatı](../PRIVACY.md)

## Mənbədən build

Android SDK 34 və JDK 17 və ya 21 tələb olunur.

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

APK bu ünvanda yaranır: `app/build/outputs/apk/debug/app-debug.apk`.
