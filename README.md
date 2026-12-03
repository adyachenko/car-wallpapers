# Обои для магнитолы

Каталог заставок для магнитолы Geely Okavango (1920×720): живые обои (ролики) и картинки. Приложение «Обои»
скачивает выбранные заставки в папку на магнитоле, чтобы поставить их фоном через Scora UI, и отправляет свои
заставки на проверку.

- Каталог: https://wallpapers.example/ — страница с фильтром по тегам, типом и сортировкой, `catalog.json`
  для приложения. Формат — [docs/CATALOG.md](docs/CATALOG.md), API загрузок и скачиваний — [docs/API.md](docs/API.md).
- Приложение: [docs/APP.md](docs/APP.md), код в `app/`.
- Модерация: http://192.168.3.33:8080/ — только из домашней сети, пользователь `admin`.

## Устройство

| Что | Где |
|---|---|
| Описание заставок | `catalog/meta.toml` (группы тегов, теги), `catalog/items/<id>.toml` |
| Файлы заставок | `media/<id>.mp4` — ролик H.264 1920×720, бесшовный цикл; `media/<id>.png` или `.jpg` — картинка 1920×720. В git не хранятся (`media/` в `.gitignore`): лежат локально у того, кто публикует, опубликованные копии — в CT 131, `/var/www/wallpapers/official/files/` |
| Страница каталога | `web/index.html` |
| Сервис `wallpapers-api` | `server/api/wallpapers_api.py` (Python stdlib + SQLite + ffmpeg), юнит `server/wallpapers-api.service`, тесты `server/api/test_wallpapers_api.py` |
| Страница модерации | `server/admin/index.html` |
| nginx | `server/nginx.conf`: `:80` — каталог и публичное API, `:8080` — модерация с Basic Auth |
| Сервер | LXC 131 `wallpapers` на Proxmox, `192.168.3.33`, Debian 13, в бэкап-джобе `backup-2e177eaa-0cd3` |
| Внешний адрес | NPM proxy host 22 `wallpapers.example` → `http://192.168.3.33:80`, сертификат 23 Let's Encrypt, Force SSL, HTTP/2 (`server/npm_host.py`) |

Файлы на сервере:

| Путь | Что | Кто пишет |
|---|---|---|
| `/var/www/wallpapers/official` → `official-<метка>/` | официальные заставки (`files/`, `posters/`, `official.json`) | `tools/publish.py` |
| `/var/www/wallpapers/index.html`, `app/` | страница каталога, APK и `latest.json` | `tools/publish.py` |
| `/var/lib/wallpapers/public/catalog.json` | `/catalog.json` | сервис |
| `/var/lib/wallpapers/public/users/` | `/users/…` — одобренные заставки пользователей | сервис |
| `/var/lib/wallpapers/incoming/` | загрузки на проверке, отдаются только на `:8080` | сервис |
| `/var/lib/wallpapers/db.sqlite` | загрузки, заставки пользователей, отметки скачиваний | сервис |
| `/opt/wallpapers-api/` | код сервиса и страница модерации | `server/deploy.sh` |

Сервис работает от пользователя `wallpapers` в песочнице systemd: писать может только в `/var/lib/wallpapers`,
память вместе с ffmpeg — до 400 МБ. `catalog.json` он собирает из `official/official.json`, одобренных заставок и
счётчиков скачиваний: сразу после одобрения, правки и удаления, по `systemctl reload wallpapers-api` и не чаще раза в
минуту после новых скачиваний. Логи — `journalctl -u wallpapers-api` в CT 131.

## Добавить заставку или картинку

1. Положить файл в `media/<id>.mp4` (ролик) или `media/<id>.png` / `media/<id>.jpg` (картинка), ровно один файл на
   `id`. `id` — латиница, цифры, `-`, не начинается с `u-`; например `winter-pixel-village`.
2. Создать `catalog/items/<id>.toml`:

   ```toml
   title = "Деревня в снегу"
   description = "Что в кадре и что движется."
   tags = ["winter", "pixel-art", "night", "village", "snowfall"]
   added = "2026-12-03"
   ```

   Теги — из `catalog/meta.toml`; новый тег сначала добавить туда, в одну из групп. Порядок в каталоге — по `added`,
   новые сверху, при равной дате — по `id`.
3. `tools/publish.py --dry-run` — проверка (H.264 1920×720 у роликов, PNG/JPEG 1920×720 у картинок) и сборка `dist/`.
4. `tools/publish.py` — выкладка на сервер и сверка того, что отдаёт https.

Выкладка идёт с ноутбука через `ssh proxmox` и `pct exec 131`: новый набор ложится в
`/var/www/wallpapers/official-<метка>/`, симлинк `official` переключается атомарно, прежний набор удаляется, затем
сервис пересобирает `catalog.json`. Заставки пользователей, отметки скачиваний и `app/` не трогаются. Убрать
официальную заставку — удалить её `toml` и файл в `media/` и опубликовать.

## Сервис: деплой

```
server/deploy.sh               # код, юнит, страница модерации, nginx; перезапуск сервиса
server/deploy.sh --password    # то же и заново записать /etc/nginx/wallpapers-admin.htpasswd из связки ключей
```

Скрипт идемпотентный: на чистом CT заводит пользователя `wallpapers`, ставит файлы (`server/install.sh` внутри CT),
включает юнит, проверяет `nginx -t` и перезагружает nginx. В CT нужны `ffmpeg`, `nginx`, `apache2-utils`.

Тесты сервиса (нужны ffmpeg и ffprobe):

```
python3 -m unittest -v server/api/test_wallpapers_api.py
```

## Модерация

http://192.168.3.33:8080/ из домашней сети, Basic Auth: пользователь `admin`, пароль — в связке ключей ноутбука
(`security find-generic-password -a admin -s car-wallpapers-admin -w`) и в Vaultwarden, запись
`car-wallpapers: модерация`. NPM на `:8080` не ведёт, снаружи страница недоступна.

На странице — очередь загрузок с превью исходника: поправить название, описание и теги, затем «Одобрить» (ролик или
картинка перекодируется в 1920×720, пока идёт работа — статус «перекодируется») или «Отклонить» с причиной, которую
увидит автор. Ниже — опубликованные заставки пользователей: правка и удаление из каталога.

## Выпуск приложения

Поднять `versionCode` и `versionName` в `app/AndroidManifest.xml`, собрать `app/build.sh`, затем
`tools/publish.py --app --notes "что нового"`: APK ляжет в `app/wallpapers-<versionName>.apk` на сервере, рядом
`app/latest.json`; установленные копии подтянут обновление сами.

## NPM

`server/npm_host.py inspect|create` ходит в API Nginx Proxy Manager (LXC 103). Токен без пароля NPM даёт
`server/npm_token.sh` (подпись ключом NPM из `/data/keys.json` в CT 103, срок час):

```
NPM_TOKEN=$(server/npm_token.sh) python3 server/npm_host.py inspect
```
