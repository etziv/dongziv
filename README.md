# ZivStream

Repositori ekstensi [CloudStream 3](https://github.com/recloudstream/cloudstream):

- **Dongziv**: donghua sub Indo dari Anichin, DonghuaFast dan DonghuaWorld dalam satu katalog.
- **LK21**: film, drama Asia dan serial barat sub Indo (LK21: lk21official + nontondrama).

## Pasang di CloudStream

1. Buka CloudStream → **Settings** → **Extensions** → **Add repository**.
2. Masukkan URL berikut:

   ```text
   https://raw.githubusercontent.com/etziv/zivstream-ext/main/repo.json
   ```

3. Buka repositori **ZivStream**, lalu instal **Dongziv** dan/atau **LK21**.
4. Di beranda, pilih provider-nya. Kalau tidak muncul, aktifkan filter **Anime** (Dongziv) atau **Movies** / **Asian Dramas** (LK21) di pemilih provider.

## Dongziv

Dulu bernama plugin **Anichin** (sampai v5). Kalau masih terpasang, hapus Anichin lalu instal Dongziv.

- Sumber: Anichin, DonghuaFast, DonghuaWorld (urutan prioritas info judul). Judul yang sama di beberapa situs jadi satu
  entri, termasuk judul yang namanya berbeda (dicocokkan lewat judul Mandarin, nama tokoh di sinopsis, tanggal rilis,
  episode terakhir; daftar grup `matches.json` di branch `data`, diperbarui manual dengan `tools/matcher`).
- Episode saling melengkapi: episode yang belum ada di satu situs diambil dari situs lain.
- Urutan server: OK.ru, lalu Rumble, lalu sisanya menurut resolusi tertinggi dan kestabilan host.
- Seksi beranda tambahan: "Hanya di DonghuaFast", "DonghuaWorld", "AI Donghua".


- Beranda: Episode Terbaru, Ongoing, Populer, Tamat, Movie.
- Pencarian, detail series, dan daftar episode lengkap. Membuka episode dari beranda cukup satu request.
- Semua server di dropdown episode diekstrak **paralel**. Server lambat/mati dihentikan setelah 10 detik sehingga tidak menahan server lain.
- **Gabungan Anichin + DonghuaFast**: judul yang ada di kedua situs tampil sebagai satu entri; episode digabung berdasarkan nomor (penomoran kedua situs sama) dan server dari kedua situs muncul bersama (server DonghuaFast diberi awalan "DonghuaFast ·"). Judul yang hanya ada di DonghuaFast tampil di seksi beranda "Hanya di DonghuaFast" dan di pencarian.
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

## LK21

Dulu bernama plugin **NontonDrama** (sampai v3, hanya series). Kalau masih terpasang, hapus NontonDrama lalu instal LK21.

- Film dari situs LK21 (`tvN.lk21official.cc`), series dari NontonDrama; satu katalog.
- Beranda: Terbaru, Ongoing (drama Korea + China yang belum tamat), Korea, China, Jepang, Barat, Thailand, Animasi
  (film dan series digabung per section).
  Pencarian lewat API pencarian situs (film dan series).
- Detail film/series lengkap dengan season/episode, pemeran, durasi, trailer.
- Server: **P2P** (HLS dari playcdn.de) dan **HYDRAX** (Abyss, sampai 1080p, termasuk video Abyss format lama yang diambil per potongan 2 MB).
  **CAST** (Byse) dan halaman **Download** memakai captcha di sisi situs, jadi tidak diambil otomatis.
- Domain otomatis: `domains.json`; film lewat `www.lk21.de` (redirect ke domain aktif) dan mirror `tvN.lk21official.cc`;
  series lewat halaman pengalih resmi LK21 (`/nontondrama`, berisi daftar domain), `dramamu.lk21.de`, dan mirror `tvN.nontondrama.vip` / `tvN.layanfilem.my`.

## Build lokal

```bash
./gradlew make                    # hasil: <Plugin>/build/<Plugin>.cs3
./gradlew Dongziv:deployWithAdb   # pasang satu plugin langsung ke perangkat/emulator
```

Butuh JDK 17 atau 21 dan Android SDK (`local.properties` → `sdk.dir=...`).
GitHub Actions membangun ulang plugin setiap push ke `main` dan menaruh hasilnya di branch `builds`.

## Penafian

Ekstensi ini hanya memproses tautan yang tersedia publik di situs sumber dan tidak menyimpan atau menghosting video apa pun.
