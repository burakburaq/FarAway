# Açık Konular

Çözümlenmemiş sorunlar bu dosyada takip edilir. Her konuya sabit bir kimlik verilir; çözüm ve doğrulama sonuçları aynı kayda eklenir.

## AK-001 — LOD0 hızlı yüzey yolunda biyom sınırı renk farkı

- Durum: Çözüldü; CPU referansı ve hızlı yol eşitliği doğrulandı.
- Tarih: 01.12.2026.
- Kapsam: LOD0 üretim optimizasyonu, yerel sütunlardan yüzey profili oluşturma ve biyom/renk önbellekleri.
- Beklenen: Hızlı yol ile tam chunk referansının yüzey yüksekliği, su, materyal, biyom ve renk çıktıları eşleşmeli; sonuç worker ve sorgu sırasına bağlı değişmemeli.
- Gözlenen: Farklı konumlarda toplam 9.248 örnek karşılaştırıldığında bazı biyom sınırlarında çimen/yaprak tonları farklı çıktı. Rapor yalnız ilk 20 farkı tutuyor; bu sayı toplam fark sayısı olarak yorumlanmamalı.
- Örnek: `TileKey[x=-256, z=-256, spacing=1, sizeSpacing=1]`, sample index 663. Yüzey yüksekliği her iki yolda 77, biomeId 57, su rengi 4159204. Tam yolda çimen/yaprak renkleri 8697982 / 6727005; hızlı yolda 8763265 / 6792289.
- Tanı noktası: X=-8176, Y=76, Z=-8174. 5×5 renk komşuluğundaki iki sorgu tam yolda forest, hızlı yolda taiga döndü. Paylaşılan tint cache'ini temizlemek tek başına farkı gidermedi; worker'ın zoom/quart biome cache'leri de temizlenince iki tint hesabı eşleşti. Bu gözlem, kesin kök neden veya hangi ilk sonucun doğru olduğu konusunda tek başına kanıt değildir.
- Araştırılacak: Biome resolver'ın sorgu sırasına bağlı davranışı; üretim ve renklendirme sorgularının cache etkileşimi; cache anahtarları ve worker sahipliği. Yükseklik/materyal eşitliği ve vanilla biyom seçimi ayrı doğrulanmalı.
- İlgili kod: `world/WorldTerrainSampler.java`, `world/NoiseColumns.java`, `world/TreeRegions.java`.
- Kanıtlar: `build/lod0-optimization/validated/native-equality.txt`, `build/lod0-optimization/validated/failure.txt`, `build/lod0-optimization/diagnose/diagnose.txt`.
- Doğrulama sınırı: İlk dört tile'ın verileri ve üçgen sayıları eşleşti; bu, geniş testin başarısızlığını geçersiz kılmaz. Geniş test renk farkında durduğu için takip eden gerçek pool/cancel senaryosu henüz tamamlanmadı. Çekirdek cache paylaşımı/duraklatma kontrolleri ayrı olarak geçti.
- Yayın durumu: Bu deneysel çalışma henüz tamamlanmış/üretime hazır kabul edilmedi. Son kullanıcıya verilen tarihli production JAR'ların üzerine bu çalışma kapsamında yazılmadı.
- Kapanış koşulu: Referans ve hızlı yollar için farklı biyomlar, sorgu sıraları, 1/çok worker ve cache soğuk/sıcak senaryolarında doğrulama; ardından pool/cancel ve LOD geometri kontrollerinin tamamlanması. Kesinleşen çözüm ve sonuçlar bu kayda eklenecek.

### Çözüm ve doğrulama — 01.12.2026

- Kök neden: MultiNoise climate indeksinin önceki en yakın sonucu tutan thread-local verisi, eşit mesafeli biyom sınırlarında sorgu sırasını sonuca taşıyordu. Yüzey ve tint cache temizliği tek başına yeterli değildi.
- Çözüm: FarAway için bağımsız climate parametre indeksi oluşturuldu; yalnız bu özel indeksin önceki-sonuç verisi her aramada sıfırlanıyor. Vanilla dünyasının indeksi değiştirilmez. Erişim desteklenmezse yerel hızlı yüzey yolu kapatılıp CPU referans yolu korunur.
- Sonuç: `build/lod0-optimization/stable-biomes/native-equality.txt` içinde sekiz konumda 9.248 örnek ve sıfır fark. Karşılaştırma yükseklik, su, materyal, biyom ve tint alanlarını içeriyor.
- Pool doğrulaması: dört worker üzerinde bir isteğin iptal edilmesi ve diğer işlerin duraklama sonrası tamamlanması geçti. GPU bağlandıktan sonraki tekrarında 213 duraklama, üç doğrulanmış density hacmi ve 507 GPU veri kullanımı görüldü; geometri üçgen sayıları CPU referansıyla eşleşti (`build/lod0-optimization/gpu-pool/pool.txt`).
- Disk cache üretim kimliği `lod-generation-3` yapıldı; eski renklendirme sonucunun yeni referans çıktısı olarak kullanılmasına izin verilmez.
- Bu doğrulama otomasyon ve veri karşılaştırmasıdır; görsel oyun kontrolü yapılmadı.
