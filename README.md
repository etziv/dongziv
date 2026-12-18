# Dongziv

Repositori ekstensi [CloudStream 3](https://github.com/recloudstream/cloudstream) khusus **Anichin** (donghua sub Indo).

## Pasang di CloudStream

1. Buka CloudStream → **Settings** → **Extensions** → **Add repository**.
2. Masukkan URL berikut:

   ```text
   https://raw.githubusercontent.com/etziv/dongziv/main/repo.json
   ```

3. Buka repositori **Dongziv**, lalu instal **Anichin**.
4. Di beranda, pilih provider **Anichin**. Kalau Anichin tidak muncul, aktifkan filter **Anime** di pemilih provider.

## Fitur

- Beranda: Episode Terbaru, Ongoing, Populer, Tamat, Movie.
- Pencarian, detail series, dan daftar episode lengkap. Membuka episode dari beranda cukup satu request.
- Semua server di dropdown episode diekstrak **paralel**. Server lambat/mati dihentikan setelah 10 detik sehingga tidak menahan server lain.
- Daftar episode dengan thumbnail per episode (lewat proxy lokal karena gambar Anichin wajib Referer).
- Domain otomatis: kalau domain aktif tidak bisa diakses, plugin mencari domain baru dari `domains.json` di repo ini, halaman pengalih `anichin.care`, lalu daftar mirror. Domain yang ditemukan disimpan.

## Kalau Anichin ganti domain

Edit [`domains.json`](domains.json) di branch `main`, misalnya `{ "anichin": "https://anichin.baru" }`. Semua pengguna ikut pindah otomatis tanpa update plugin.

## Server yang didukung

| Server | Cara kerja |
| :--- | :--- |
| OK.ru, Dailymotion | API resmi (Dailymotion langsung, tanpa player iklan) |
| New Player / Abyss | Data didekripsi (AES-CTR), video diputar lewat proxy lokal yang mendekripsi 64 KB pertama |
| Mega | File didekripsi penuh lewat proxy lokal |
| Rumble | Halaman embed diambil lewat DNS-over-HTTPS (rumble.com diblokir DNS ISP) |
| StreamRuby, VidHide, StreamWish, Earnvids, StreamHide, Filelions, Acefile | Unpack script player |
| StreamHG | Mirror acak (vibuxer/hanerix/audinifer) dicoba berurutan |
| Dood, Filemoon, Vidara, D-Tube, Pixeldrain, Odysee, Linkbox, RPMShare | Extractor khusus |
| Lainnya (Vidguard, Mp4upload, dll.) | Extractor bawaan CloudStream |

Server yang memang sudah mati di sisi host (StreamSB, Fembed, short.icu, turbovidhls, uploads.mobi) tidak akan menghasilkan link.

## Build lokal

```bash
./gradlew Anichin:make            # hasil: Anichin/build/Anichin.cs3
./gradlew Anichin:deployWithAdb   # pasang langsung ke perangkat/emulator
```

Butuh JDK 17 atau 21 dan Android SDK (`local.properties` → `sdk.dir=...`).
GitHub Actions membangun ulang plugin setiap push ke `main` dan menaruh hasilnya di branch `builds`.

## Penafian

Ekstensi ini hanya memproses tautan yang tersedia publik di situs Anichin dan tidak menyimpan atau menghosting video apa pun.
