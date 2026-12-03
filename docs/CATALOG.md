# Формат каталога

Каталог — `https://wallpapers.example/` (LXC 131): nginx отдаёт файлы, сервис `wallpapers-api` принимает
загрузки и скачивания ([API.md](API.md)) и собирает `catalog.json`. Все пути в `catalog.json` относительные, от
адреса самого `catalog.json`.

```
/catalog.json                    описание каталога (формат ниже), собирает сервис
/official/                       заставки из репозитория, выкладывает tools/publish.py
  official.json                  их описание для сервиса (теги, заставки без downloads и source)
  files/<id>.mp4|.jpg|.png       ролик или картинка
  posters/<id>.jpg               постер 960×360
/users/                          одобренные заставки пользователей, кладёт сервис
  files/<id>.mp4|.jpg|.png
  posters/<id>.jpg
/app/latest.json                 последняя версия приложения «Обои»
/app/wallpapers-<версия>.apk
/index.html                      страница каталога для браузера
/api/…                           API сервиса
```

## catalog.json, format 3

```json
{
  "format": 3,
  "updated": "2026-12-03T12:00:00Z",
  "tagGroups": [
    {"id": "season", "title": "Сезон"},
    {"id": "style", "title": "Стиль"}
  ],
  "tags": [
    {"id": "winter", "title": "Зима", "group": "season"},
    {"id": "pixel-art", "title": "Пиксель-арт", "group": "style"}
  ],
  "items": [
    {
      "id": "winter-pixel-village",
      "type": "video",
      "title": "Деревня ночью",
      "description": "Дым из труб, окна гаснут и загораются, падает снег, пролетает метеор.",
      "tags": ["winter", "pixel-art", "night", "village", "snowfall"],
      "file": "official/files/winter-pixel-village.mp4",
      "poster": "official/posters/winter-pixel-village.jpg",
      "width": 1920,
      "height": 720,
      "duration": 20.0,
      "size": 2786123,
      "sha256": "64 hex-цифры в нижнем регистре",
      "added": "2026-12-03T12:00:00Z",
      "downloads": 12,
      "source": "official"
    },
    {
      "id": "u-7f3a9c2b",
      "type": "image",
      "title": "Мой двор",
      "description": "",
      "tags": ["winter"],
      "file": "users/files/u-7f3a9c2b.jpg",
      "poster": "users/posters/u-7f3a9c2b.jpg",
      "width": 1920,
      "height": 720,
      "size": 412345,
      "sha256": "…",
      "added": "2026-12-04T09:30:00Z",
      "downloads": 0,
      "source": "user"
    }
  ]
}
```

- `id` — латиница, цифры и `-`. У заставок пользователей `id` начинается с `u-`. Имя файла на магнитоле —
  `<id>` и расширение из `file`.
- `type`: `video` — живые обои, ролик H.264 1920×720 без звука, по кругу; `image` — картинка 1920×720, `.jpg` или
  `.png`. У картинки нет `duration`.
- Всё описание заставки — теги: `tags` из `tags[].id`, у каждого тега группа из `tagGroups`. Каждая группа — блок
  фильтров, тег без заставок не показывается. Фильтр по нескольким тегам — пересечение.
- `added` — время появления в каталоге, UTC. `items` идут от новых к старым — это порядок «Новые».
  «Популярные» — по `downloads` по убыванию, при равенстве — в порядке `items`.
- `downloads` — сколько разных установок приложения и браузеров скачали заставку целиком ([API.md](API.md),
  `POST /api/downloads`). Обновляется не сразу: сервис пересобирает каталог не чаще раза в минуту.
- `source`: `official` — из репозитория, `user` — загружена с магнитолы и одобрена.
- `size` и `sha256` — для проверки скачанного файла.
- Неизвестные поля клиент пропускает; каталог другого `format` клиент не читает и просит обновиться.

## app/latest.json, format 1

```json
{"format": 1, "versionCode": 1, "versionName": "1.0.0",
 "url": "wallpapers-1.0.0.apk", "size": 123456, "sha256": "…", "notes": "что нового"}
```

`url` — относительно `app/latest.json`.
