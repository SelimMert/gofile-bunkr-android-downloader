# BulkVault — Gofile.io & Bunkr Toplu İndirici (Android)

**BulkVault**, Gofile.io klasörlerini (alt klasörler ve şifreli klasörler dahil) ve Bunkr albümlerini (sayfalama ve şifreli API çözücü dahil) tek seferde Android cihazınıza indirmek için geliştirilmiş modern bir Jetpack Compose (Material 3) uygulamasıdır.

## Özellikler
- **Toplu Link Kuyruğu:** Birden fazla Gofile.io ve Bunkr linkini alt alta yapıştırıp sırayla indirebilirsiniz.
- **Eşzamanlı (Paralel) İndirme:** Ayarlardan 1–6 arası paralel indirme seçimi (varsayılan 3).
- **Canlı Hız & İlerleme Takibi:** Dosya başına ve toplam indirme hızı (`MB/s`), ilerleme çubuğu, duraklat/devam et, tekil/toplu iptal ve başarısızları yeniden deneme.
- **Otomatik Alt Klasör & Mevcutları Atlama:** Her albüm/klasör `Downloads/BulkVault/<AlbümAdı>/` altına kaydedilir; daha önce inmiş dosyalar otomatik atlanır.
- **Arka Plan Desteği (Foreground Service):** Ekran kapansa bile indirme bildirim çubuğundan devam eder ve bildirimden duraklatılıp iptal edilebilir.
- **Paylaşım Desteği:** Tarayıcıdan veya uygulamalardan "Paylaş -> BulkVault" diyerek link gönderebilirsiniz.

## Dosya Kayıt Konumu
İndirilen tüm dosyalar Android telefonunuzun **İndirilenler (Downloads)** klasöründe:
`Downloads/BulkVault/<Albüm veya Klasör Adı>/` altında saklanır.
