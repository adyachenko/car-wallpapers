# Обои для магнитолы

Каталог заставок для магнитолы Geely Okavango (1920×720): живые обои (ролики) и картинки. Приложение «Обои»
скачивает выбранные заставки в папки, которые видит Scoro UI (лаунчер прошивки Lunaris), ставит их фоном и
отправляет свои заставки на проверку.

- Каталог: сайт в LXC 131 — страница с фильтром по тегам, типом и сортировкой и загрузкой своей заставки на
  проверку (с окном обрезки под 1920×720), `catalog.json`
  для приложения. Формат — [docs/CATALOG.md](docs/CATALOG.md), API — [docs/API.md](docs/API.md).
- Приложение: [docs/APP.md](docs/APP.md), код в `app/`.
- Модерация: http://192.168.3.33:8080/ — только из домашней сети, пользователь `admin`.

В репозитории — код, страница каталога, приложение, документация и CI. Заставки и словарь тегов — данные сервиса:
они живут в его базе и файлах на сервере и заводятся через страницу модерации.

## Устройство

| Что | Где |
|---|---|
| Сервис `wallpapers-api` | `server/api/wallpapers_api.py` (Python stdlib + SQLite + ffmpeg), юнит `server/wallpapers-api.service`, тесты `server/api/test_wallpapers_api.py` |
| Страница модерации | `server/admin/index.html` |
| Страница каталога | `web/index.html`, окно обрезки `web/crop.js` (его же берёт страница модерации) |
| nginx | `server/nginx.conf`: `:80` — каталог и публичное API, `:8080` — модерация с Basic Auth |
| Установка на сервер | `server/install.sh` (в CT), `server/deploy.sh` (с ноутбука) |
| Автодеплой | `server/autodeploy.py`, юниты `server/wallpapers-deploy.service` и `.timer`, тесты `server/test_autodeploy.py` |
| CI | `.github/workflows/test.yml` |
| Выпуск APK | `tools/release.py` |
| Сервер | LXC 131 `wallpapers` на Proxmox, `192.168.3.33`, Debian 13, в бэкап-джобе `backup-2e177eaa-0cd3` |
| Внешний адрес | NPM proxy host 22 (домен — из `~/.config/car-wallpapers/site`) → `http://192.168.3.33:80`, сертификат 23 Let's Encrypt, Force SSL, HTTP/2 (`server/npm_host.py`) |

Файлы на сервере:

| Путь | Что | Кто пишет |
|---|---|---|
| `/var/lib/wallpapers/db.sqlite` | заставки, словарь тегов, загрузки, отметки скачиваний | сервис |
| `/var/lib/wallpapers/public/` | `catalog.json`, `files/`, `posters/` — отдаются как `/catalog.json`, `/files/…`, `/posters/…` | сервис |
| `/var/lib/wallpapers/incoming/` | загрузки на проверке, отдаются только на `:8080` | сервис |
| `/var/www/wallpapers/site/` | страница каталога (`web/`) | `server/install.sh` |
| `/var/www/wallpapers/app/` | APK и `latest.json` | `tools/release.py` |
| `/opt/wallpapers-api/` | код сервиса и страница модерации | `server/install.sh` |
| `/opt/wallpapers-deploy/`, `/var/lib/wallpapers-deploy/` | автодеплой и его состояние | `server/install.sh`, автодеплой |

Сервис работает от пользователя `wallpapers` в песочнице systemd: писать может только в `/var/lib/wallpapers`,
наружу ходить не может (`server/wallpapers-egress.nft`), память вместе с ffmpeg — до 400 МБ. `catalog.json` он
собирает из базы: сразу после любой правки на модерации, по `systemctl reload wallpapers-api` и не чаще раза в
минуту после новых скачиваний. Логи — `journalctl -u wallpapers-api` в CT 131.

## Добавить заставку

На странице модерации, вкладка «Загрузить»: файл, название, описание, теги — «Загрузить». У файла с
пропорциями не 8:3 сначала открывается окно обрезки: что в рамке, то и попадёт в каталог. Заставка
попадает в каталог сразу после обработки, без очереди. Ролик H.264 ровно 1920×720 и картинка PNG или JPEG ровно
1920×720 не перекодируются — у них убираются только метаданные; остальное приводится к 1920×720 так же, как
загрузки пользователей ([docs/API.md](docs/API.md), «Обработка»). Загрузки с магнитол и со страницы каталога ждут
проверки на вкладке «На проверке»: на превью видна рамка, которую выбрал автор, или обрезка по центру. На вкладке
«Каталог» заставки правятся и удаляются, на вкладке «Теги» — группы и теги: добавить, переименовать, перенести,
поменять порядок, удалить. Новый тег можно завести и прямо в карточке: «+» в конце группы — название — Enter; тег
попадает в словарь и сразу отмечается на этой заставке (сохраняется кнопкой карточки).

## Модерация

http://192.168.3.33:8080/ из домашней сети, Basic Auth: пользователь `admin`, пароль — в связке ключей ноутбука
(`security find-generic-password -a admin -s car-wallpapers-admin -w`) и в Vaultwarden, запись
`car-wallpapers: модерация`. NPM на `:8080` не ведёт, снаружи страница недоступна.

## CI и деплой

Каждый push и pull request на GitHub (`adyachenko/car-wallpapers`) гоняет workflow `test`
(`.github/workflows/test.yml`, job `test`): `ruff check server tools`, тесты сервиса и автодеплоя, `app/test.sh` и
сборку APK одноразовым ключом.

Прод сам забирает `main`: в CT 131 `wallpapers-deploy.timer` раз в 2 минуты запускает `server/autodeploy.py`. Тот
смотрит SHA `main` на GitHub; новый SHA ставится, когда check run `test` этого коммита завершился успешно: tarball
коммита распаковывается во временный каталог и из него запускается `server/install.sh`. Пока тесты идут —
следующий запуск проверит снова; упали или упал `install.sh` — SHA отвергается и больше не проверяется, прод
остаётся на прежней версии до следующего коммита. Сетевые ошибки ничего не меняют. Журнал —
`journalctl -u wallpapers-deploy` в CT 131, состояние — `/var/lib/wallpapers-deploy/deployed` (SHA на проде) и
`rejected`.

```
systemctl enable --now wallpapers-deploy.timer    # включить
systemctl disable --now wallpapers-deploy.timer   # выключить
systemctl start wallpapers-deploy                 # проверить main прямо сейчас
```

`server/install.sh` идемпотентный: ставит сервис, автодеплой и юниты (таймер не включает), страницу модерации,
страницу каталога, nginx (конфиг, который не проходит `nginx -t`, не применяется), правило nftables, перезапускает
сервис и перезагружает nginx. Данные сервиса и `app/` не трогает.

## Бутстрап и ручная установка

```
server/deploy.sh               # установить server/ и web/ рабочей копии в CT 131
server/deploy.sh --password    # то же и заново записать /etc/nginx/wallpapers-admin.htpasswd из связки ключей
```

Нужен CT с `ffmpeg`, `nginx`, `apache2-utils` и `python3`. На пустом CT скрипт заводит пользователя `wallpapers` и
всё ставит; пустая база — пустой каталог и пустой словарь тегов, дальше всё заводится на модерации. После ручной
установки SHA на проде считается неизвестным: включённый таймер следующим запуском поставит `main`.

Тесты (нужны ffmpeg и ffprobe):

```
python3 -m unittest -v server/api/test_wallpapers_api.py server/test_autodeploy.py
```

## Выпуск приложения

Поднять `versionCode` и `versionName` в `app/AndroidManifest.xml`, собрать `app/build.sh` (релизный ключ), затем
`tools/release.py --notes "что нового"`: APK ляжет в `/var/www/wallpapers/app/wallpapers-<versionName>.apk`, рядом
`latest.json`; скрипт сверяет их по https. Установленные копии подтянут обновление сами.

## NPM

`server/npm_host.py inspect|create` ходит в API Nginx Proxy Manager (LXC 103). Токен без пароля NPM даёт
`server/npm_token.sh` (подпись ключом NPM из `/data/keys.json` в CT 103, срок час):

```
NPM_TOKEN=$(server/npm_token.sh) python3 server/npm_host.py inspect
```
