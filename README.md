# Animevietsub CloudStream Plugin (Elv0nne/cloudstream)

Plugin **Animevietsub** (`version = 70`, package `recloudstream`) được dịch ngược và viết lại hoàn chỉnh bằng Kotlin sạch, hướng tới repo **`Elv0nne/cloudstream`**.

## Cấu trúc dự án

- `build.gradle.kts` — Cấu hình `cloudstream { setRepo("https://github.com/Elv0nne/cloudstream") }`. Tự động ưu tiên `libs/cloudstream3.jar` nếu bạn copy jar build từ repo `Elv0nne/cloudstream`.
- `Animevietsub/build.gradle.kts` — Metadata plugin (`version = 70`, `language = "vi"`, `tvTypes = Anime/Cartoon/Movie`).
- `Animevietsub/src/main/kotlin/recloudstream/AnimeVietsubPlugin.kt` — Entry point (`@CloudstreamPlugin`).
- `Animevietsub/src/main/kotlin/recloudstream/AnimeVietsubProvider.kt` — Toàn bộ provider:
  - `getBaseUrl()` (theo dõi redirect từ `https://bit.ly/animevietsubtv`) & `fetchWithBypass()` (quản lý cookie + `window.location.href` redirect).
  - `getMainPage()` (Mới Cập Nhật, Sắp Chiếu, Xem Nhiều Trong Ngày) & phân trang.
  - `search()` (ưu tiên `/ajax/suggest`, fallback `/tim-kiem/`).
  - `load()` (song song info + watch page, `extractInfoMeta`, recommendations, cast, movie/series/upcoming).
  - `loadLinks()` (POST `/ajax/player` song song cho các server).
  - Giải mã đầy đủ **GoogleApis CDN / AVS** (`parseEnvelope`, `stringUnshuffle`, `descramble`, AES/GCM playlist, AES/CTR segment URLs, `X-Seg-Proof` HMAC-SHA256 & `kwm1` mask, `prefetchSegKeys`).
  - `getVideoInterceptor()` (trả playlist đã giải mã, cache/ký `seg-key`, và cắt vỏ **PNG prefix** trên segment `.ts` với `AVS_TS_SYNC = 0x47`).
- `Animevietsub/src/main/kotlin/recloudstream/AvsPv.kt` — Bộ thông dịch JS + DOM + CSS box model native để giải `_avsPv` và patch JWT `jti` bằng LCG.
- `Animevietsub/src/main/kotlin/recloudstream/abyss/AbyssPlayer.kt` — AbyssPlayer/Hydrax extractor + `RelayBody` LRU cache.
- `Animevietsub/src/main/kotlin/recloudstream/migration/ProviderDomainMigration.kt` & `SiteUrl.kt` — Tự động migrate lịch sử xem/yêu thích khi đổi tên miền.
- `repo.json` & `.github/workflows/build.yml` — Manifest repo & CI build `.cs3` / `plugins.json`.

## Cách build

1. Copy `cloudstream3.jar` từ repo `Elv0nne/cloudstream` vào `libs/cloudstream3.jar` (tùy chọn; mặc định dùng stub `com.lagradost:cloudstream3:pre-release`).
2. Chạy:
   ```bash
   gradle :Animevietsub:make
   ```
   File `.cs3` sẽ nằm trong `Animevietsub/build/Animevietsub.cs3`.
