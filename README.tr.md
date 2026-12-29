[🇬🇧 English](README.md) | [🇹🇷 Türkçe](README.tr.md)

# TabWatch

**Sürüm:** `v1.3.2` (Tablet `v1.3.2` / Saat `v1.3.1`)

Google Play Services Data Layer veya bulut sunuculara ihtiyaç duymadan, **Android Tablet** ile **Wear OS Saat** arasında doğrudan **Bluetooth Low Energy (BLE) GATT** üzerinden çalışan hafif ve düşük gecikmeli bir köprü uygulamasıdır. Tabletinizi bileğinizden yönetin, bildirimleri aynalayıp yanıtlayın, medya ve sesi döner çerçeve/kurma koluyla kontrol edin, sesli veya yazılı not gönderin ve tablet durumunu anlık takip edin.

---

## Temel Özellikler

- **Doğrudan BLE GATT Köprüsü:** Android Tablet BLE GATT sunucusu (`TabletBleServerService`), Wear OS Saat ise BLE GATT istemcisi (`WatchBleClientService`) olarak çalışır. Yüksek MTU pazarlığı (517 bayta kadar), parçalı JSON aktarımı (`BleChunker`) ve HMAC-SHA256 imzalı komut protokolü (`TabWatchProtocol`) kullanır.
- **Çift Taraflı BLE Cihaz Seçimi ve Onay Ekranı:**
  - **Saat tarafı:** Yakındaki TabWatch yayın yapan Android Tabletleri tarar ve eşleştirme listesinden hedef tableti seçmenizi sağlar.
  - **Tablet tarafı:** Bağlanmak isteyen saatler onay kuyruğuna düşer; veri veya komut alışverişi başlamadan önce tablet ekranından saati açıkça **Onayla** veya **Reddet** ile yönetebilirsiniz. İki taraftan da eşleşme sıfırlanabilir.
- **Bildirim Aynalama ve Yanıtlama:** Android Tabletteki aktif bildirimleri saate aynalar, bildirimleri uzaktan kapatmanıza izin verir ve saat üzerinden doğrudan metin/sesle dikte edilmiş yanıt göndermenizi sağlar.
- **Medya & Ses / Rotary Kontrolü:** Çalan medya başlığını, sanatçıyı ve uygulamayı gösterir; Oynat/Duraklat, Sonraki ve Önceki kontrollerini sunar. Saatin **döner çerçevesi / kurma kolu (rotary)** veya ekran butonlarıyla tablet ses seviyesini hassas şekilde ayarlayabilir, zil modlarını (Normal / Titreşim / Sessiz) değiştirebilirsiniz.
- **Sesli ve Yazılı Not (Saat → Tablet):** Saatten sesli not kaydedebilir veya yazılı/dikte not gönderebilirsiniz. Yazılı notlar tablette otomatik olarak panoya kopyalanır, sesli kayıtlar ise tablet arayüzünden tek dokunuşla dinlenebilir.
- **Hızlı Uygulamalar:** Tabletinizdeki sık kullanılan uygulamaları (ve varsayılan tarayıcıyı) saat üzerinden uzaktan başlatın.
- **Ekran Kilitleme, Uyandırma ve Çaldırma:** Tabletin ekranını uyandırın, Erişilebilirlik Servisi üzerinden uzaktan kilitleyin veya tableti bulmak için yüksek sesli zil çaldırın.
- **Wear OS Tile & Now Bar (Ongoing Activity):** Bağlantı durumu, pil yüzdesi, sıcaklık ve aktif medya bilgisini gösteren Wear OS Tile ile saatin aktif çubuğundan / Now Bar alanından hızlı erişim sağlayan Ongoing Activity desteğine sahiptir.

---

## Proje Yapısı

```text
tab-watch/
├── tablet/   # Android Tablet uygulaması (com.tabwatch.tablet) — BLE GATT Sunucu & Panel
├── wear/     # Wear OS Saat uygulaması (com.tabwatch.wear) — BLE GATT İstemci, Tile & Saat Arayüzü
└── shared/   # Ortak BLE paketleme ve HMAC imzalı JSON protokol kaynakları
```

---

## Gereksinimler

- **Derleme ortamı:** JDK 17+, Android SDK (Compile & Target SDK 36), `adb` (Android Platform Tools)
- **Android Tablet:** Android 11+ (API 30+), Bluetooth Low Energy (BLE Peripheral yayını) desteği
- **Wear OS Saat:** Wear OS 3.0+ (API 30+), Bluetooth Low Energy (BLE Central) desteği

---

## 0'dan Derleme ve Kurulum

1. **Depoyu klonlayın veya proje dizinine geçin:**
   ```bash
   cd tab-watch
   ```

2. **Her iki APK dosyasını derleyin** (varsayılan `release` yapılandırması doğrudan test/kurulum için debug imzası kullanır; dilerseniz kendi keystore imzanızı ekleyebilirsiniz):
   ```bash
   ./gradlew assembleRelease
   ```
   Oluşturulan APK çıktıları:
   - Tablet: `tablet/build/outputs/apk/release/tablet-release.apk`
   - Saat: `wear/build/outputs/apk/release/wear-release.apk`

3. **Android Tablete kurun** (USB veya kablosuz ADB üzerinden):
   ```bash
   adb -s <tablet-seri-no> install -r tablet/build/outputs/apk/release/tablet-release.apk
   ```

4. **Wear OS Saate kurun** (önce saatte Geliştirici Seçenekleri altından ADB / Kablosuz Hata Ayıklamayı açın):
   ```bash
   adb -s <saat-seri-no> install -r wear/build/outputs/apk/release/wear-release.apk
   ```

---

## İlk Eşleştirme ve İzinler

### 1. Çalışma Zamanı İzinlerini Verin
- **Android Tablet üzerinde:** **TabWatch Tablet** uygulamasını açın; arka plan BLE sunucusunun kesintisiz yayın yapabilmesi için **Bluetooth / Yakındaki Cihazlar** (`BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`) ve **Bildirim** (`POST_NOTIFICATIONS`) izinlerini onaylayın.
- **Wear OS Saat üzerinde:** **TabWatch** uygulamasını açın; **Bluetooth / Yakındaki Cihazlar**, **Konum** (`ACCESS_FINE_LOCATION` — Android BLE taraması için gereklidir), **Mikrofon** (`RECORD_AUDIO` — sesli notlar için) ve **Bildirim** (Ongoing Activity / Now Bar görünümü için) izinlerini onaylayın.

### 2. Özel Tablet Servislerini Etkinleştirin
Android Tablet kontrol panelindeki durum butonlarına dokunarak (veya Sistem Ayarları üzerinden) şu iki izni açın:
- **Bildirim Erişimi (`NotificationListenerService`):** Tablet bildirimlerinin saate aktarılması, saatten yanıt gönderilmesi ve medya oturumu bilgilerinin/kontrollerinin okunması için gereklidir.
- **Erişilebilirlik Servisi (`AccessibilityService`):** Saatten gönderilen **Ekranı Kilitle** komutunun çalışabilmesi için gereklidir.

### 3. Cihazları Eşleştirin ve Onaylayın
1. Her iki cihazda da Bluetooth'un açık olduğundan ve **TabWatch Tablet** ekranında BLE yayınının aktif göründüğünden emin olun.
2. **Wear OS Saat** üzerindeki eşleştirme ekranında Android Tablet göründüğünde üzerine dokunarak bağlantıyı başlatın.
3. **Android Tablet** ekranında **Onay Bekleyen Saat** kartından gelen isteği kontrol edip **Onayla** butonuna dokunun.
4. Onay verildikten sonra cihazlar birbirini hatırlar ve BLE menziline girdiklerinde otomatik olarak yeniden bağlanır.
