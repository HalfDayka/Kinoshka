# Stream proxy: контракт первого инкремента

Цель: локальный HTTP-прокси на Rust для HLS/сегментов, который подставляет
заголовки провайдера, переписывает плейлисты и работает одинаково на desktop и
Android. Это прототип; Kotlin-путь без прокси остаётся рабочим фолбэком.

Статус: Rust-ядро и desktop-интеграция готовы. Прокси включён для desktop HLS
(`.m3u8`) с непустыми заголовками; Android-проводка и Cast пока не включены.
Kill switch: `KINO_STREAM_PROXY=0` или `-Dkino.streamProxy=0`.

## C ABI

```c
typedef struct KinoStreamProxy KinoStreamProxy;

KinoStreamProxy* kino_proxy_start(const char* host, uint32_t port, uint32_t* out_port);
char* kino_proxy_base_url(KinoStreamProxy* proxy);            // malloc string, free kino_string_free
char* kino_proxy_register(KinoStreamProxy* proxy,
                          const char* url,
                          const char* headers_json);          // malloc string, free kino_string_free
int kino_proxy_unregister(KinoStreamProxy* proxy, const char* id_or_url); // 1 = removed
void kino_proxy_stop(KinoStreamProxy* proxy);                 // останавливает сервер и освобождает handle
```

- `host` — обычно `127.0.0.1`; `port = 0` — эфемерный, фактический в `out_port`.
- `headers_json` — JSON-объект `{"Referer":"...","User-Agent":"..."}` (UTF-8).
- `kino_proxy_register` всегда возвращает `http://host:port/s/<id>`; сервер сам
  решает, плейлист это или байты. Вложенные варианты/сегменты получают
  собственные короткие `/s/<id>`, а не `?u=<base64url>`: подписанные URL
  провайдеров бывают длиннее лимита request-line.
- `null`/`0` — ошибка. Строки освобождаются `kino_string_free`.
- Все FFI-функции ловят панику через `catch_unwind`; `stop` идемпотентен.
- Маршруты имеют idle TTL 6 часов и жёсткий cap 8192; при переполнении
  вытесняется least-recently-used. `unregister` принимает `id`, `/s/<id>` или
  полный `http(s)://host:port/s/<id>`; in-flight запрос уже держит копию Route.

## HTTP-поведение

- `GET/HEAD /s/<id>` — upstream из регистрации. `?u=...` остаётся только как
  обратная совместимость для старых клиентов; текущий rewrite его не создаёт.
- `OPTIONS *` — CORS preflight.
- Только `http`/`https`; иначе 400.
- Upstream-заголовки из регистрации; `Range` пробрасывается; `User-Agent`
  по умолчанию, если его нет. `Accept-Encoding: identity`, чтобы не отдавать
  декодированное тело с чужим `Content-Length`.
- Редиректы следуются; база для rewrite — финальный URL.
- Если ответ — HLS (`Content-Type: *mpegurl*` или тело `#EXTM3U`), переписать:
  - строки-URI и все `URI="..."` (`EXT-X-KEY`, `EXT-X-MAP`, `EXT-X-MEDIA`,
    `EXT-X-I-FRAME-STREAM-INF`);
  - `#EXT-X-ENDLIST` не добавлять и не удалять (live/VOD сохраняются);
  - остальные строки/комментарии не трогать.
- CORS-ответ: `Access-Control-Allow-Origin: *`,
  `Access-Control-Allow-Headers: Range, Content-Type, Origin`,
  `Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges`,
  `Access-Control-Allow-Methods: GET, OPTIONS`.
- `Range`: вернуть статус upstream (200/206), `Content-Range`/`Content-Length`/
  `Accept-Ranges`; тело как есть.
- Плейлисты отдавать `application/vnd.apple.mpegurl`; остальное — upstream
  `Content-Type`, иначе по расширению (`video/mp4`, `video/mp2t`, `audio/aac`).
- Не логировать полные upstream URL/подписанные query — только id/статус.

## Ограничения прототипа

- Тело читается в память; для HLS-сегментов это приемлемо, для больших MP4 —
  позже потоковая передача.
- Один общий набор заголовков на все вложенные URL.
- LAN/Cast-режим (bind `0.0.0.0`) не включается по умолчанию: только loopback.
- Kotlin-фолбэк при отсутствии native-прокси — исходный URL без изменений.

## JNI/JNA

JNI (AndroidRustCore):
`nativeProxyStart(host, port): Long`, `nativeProxyBaseUrl(handle): String?`,
`nativeProxyRegister(handle, url, headersJson): String?`,
`nativeProxyStop(handle)`.

JNA (DesktopRustCore): те же четыре вызова через C ABI; строки — UTF-8,
`kino_string_free` обязателен.

## Реализация

- Зависимости: `tiny_http 0.12` (listener), `ureq 3.5` с `rustls` (upstream).
- Rust: `rust/src/proxy.rs`, C ABI в `lib.rs`, JNI в `jni_bridge.rs`.
- Desktop: `StreamProxyNative`/`StreamProxy`, JNA в `DesktopRustCore`,
  врезка в `PlayerScreen` (HLS + заголовки), `MpvNative` очищает stale headers.
- `register` не делает запрос upstream: одноразовые подписанные URL не
  расходуются; тип ответа и redirect-база определяются на реальном GET/HEAD.

## Критерии готовности

- [x] `cargo test --release` + clippy (обычный и jni).
- [x] Rust-интеграционный тест: локальный upstream → прокси → rewrite + Range.
- [x] `cargo ndk` arm64/armv7 собираются с TLS-зависимостями.
- [x] Desktop JNA стартует и регистрирует поток.
- [x] Без native-прокси приложение работает как раньше.
- [ ] Android-проводка (отдельный инкремент; сейчас JNI-символы есть, провайдер не ставится).
- [ ] Cast/LAN-режим (отдельное решение; `CastRelayServer` пока остаётся).

## Дальше

1. `forceHls` для extensionless HLS (`/stream/UTN...`).
2. SSRF-защита: allowlist/подпись `u`, блок private/link-local/metadata,
   валидация redirect-хостов, запрет Cookie/Authorization на чужой хост.
3. Потоковая передача больших тел вместо буфера в память.
4. Android-интеграция только при подтверждённом кейсе (mpv уже умеет headers);
   Cast — отдельный LAN-контракт, не этот loopback-прокси.
5. Desktop Alloha: текущий iframe требует WebView/JS anti-bot; без него
   источник честно отключён на desktop. Решение — отдельный spike (WebView2/CEF)
   или оставить Android-only.
