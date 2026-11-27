# Киношка · телеметрия и админка

Мини-сервер на чистом Python (без зависимостей) + веб-админка. Собирает
анонимные запуски Android/Desktop и показывает сводку: всего пользователей,
сегодня, MAU, DAU, новые установки, платформы и версии.

## Быстрый старт локально

```bash
export KINOSHKA_ADMIN_TOKEN='длинный-случайный-токен'
export KINOSHKA_CLIENT_KEY='kino-2026'
export ANISTREAM_API_KEY='партнёрский-ключ-anistream'
python server/telemetry_server.py --host 127.0.0.1 --port 8088
```

Открыть `http://127.0.0.1:8088/admin`, вставить токен.

Проверка API:

```bash
curl -X POST http://127.0.0.1:8088/api/v1/telemetry \
  -H 'Content-Type: application/json' \
  -H 'X-Kino-Key: kino-2026' \
  -d '{"install_id":"11111111-1111-4111-8111-111111111111","event":"app_open","app_version":"1.1.11-beta.17","platform":"android","ts":1794900000000}'

curl 'http://127.0.0.1:8088/api/v1/stats?days=30' \
  -H 'X-Admin-Token: длинный-случайный-токен'

curl 'http://127.0.0.1:8088/api/v1/anistream/title?key=shikimori:17895'
```

Прокси AniStream кэширует успешные ответы на 300 секунд и держит исходящий
лимит ниже 60 запросов/мин. Ключ передаётся только на сервере в заголовке
`X-Api-Key`; в APK и git его быть не должно.

## Переменные окружения

| Переменная | Назначение | По умолчанию |
|---|---|---|
| `KINOSHKA_ADMIN_TOKEN` | токен для `/api/v1/stats`; без него статистика закрыта | пусто |
| `KINOSHKA_CLIENT_KEY` | общий ключ приложения; должен совпадать с `UsageTelemetry.CLIENT_KEY` | `kino-2026` |
| `KINOSHKA_DB` | путь к SQLite | `server/telemetry.sqlite3` |
| `ANISTREAM_API_KEY` | партнёрский ключ AniStream для `/api/v1/anistream/*`; без него прокси отвечает 503 | пусто |
| `ANISTREAM_API_BASE` | базовый URL партнёрского API | `https://anistream.ru/api/public/v1` |

`KINOSHKA_CLIENT_KEY` не секрет: он лежит в APK и лишь отсекает случайный мусор.
Настоящая защита админки — `KINOSHKA_ADMIN_TOKEN`, его нельзя коммитить.

## Nginx (рядом с updates.json)

```nginx
location /kinoshka/api/ {
    proxy_pass http://127.0.0.1:8088/api/;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
}

location = /kinoshka/admin {
    return 302 /kinoshka/admin/;
}
location /kinoshka/admin/ {
    proxy_pass http://127.0.0.1:8088/admin/;
    proxy_set_header Host $host;
}
```

Клиент обращается к `https://kinoshka.tw1.su/kinoshka/api/v1/telemetry`
(константа в `shared/.../UsageTelemetry.kt`). Если API будет на другом домене,
поправьте `ENDPOINT` и пересоберите приложение.

## systemd

```ini
[Unit]
Description=Kinoshka telemetry
After=network.target

[Service]
User=kinoshka
WorkingDirectory=/opt/kinoshka/server
Environment=KINOSHKA_ADMIN_TOKEN=replace-me
Environment=KINOSHKA_CLIENT_KEY=kino-2026
Environment=ANISTREAM_API_KEY=replace-me
ExecStart=/usr/bin/python3 /opt/kinoshka/server/telemetry_server.py --host 127.0.0.1 --port 8088
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
```

## Что пишется в базу

- `users`: `install_id` (случайный UUID), `first_seen`, `last_seen`, `platform`, `app_version`;
- `events`: `install_id`, `event`, `day`, `ts`, `app_version`, `platform`;
- уникальность `(install_id, event, day)` — один `app_open` на установку в день.

Никаких аккаунтов, e-mail, имён, файлов и IP в базе нет. IP используется только
веб-сервером для доставки ответа и не сохраняется приложением.

## Дальше

- добавить `session`/`play` события (сервер уже принимает их, клиент пока шлёт
  только `app_open`);
- закрыть `/admin` basic-auth на уровне nginx, если токен в URL неудобен;
- сделать выгрузку CSV из `/api/v1/stats` или отдельным endpoint.
