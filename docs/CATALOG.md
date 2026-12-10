# Формат каталога

Каталог — сайт в LXC 131 (адрес — в `~/.config/car-wallpapers/site`, в репозитории его нет): nginx отдаёт файлы, сервис `wallpapers-api` хранит
заставки и словарь тегов, принимает загрузки и скачивания ([API.md](API.md)) и собирает `catalog.json`. Все пути в
`catalog.json` относительные, от адреса самого `catalog.json`.

```
/catalog.json                    описание каталога (формат ниже), собирает сервис
/files/<id>.mp4|.jpg|.png        ролик или картинка
/posters/<id>.jpg                постер 960×360
/app/latest.json                 последняя версия приложения «Обои»
/app/wallpapers-<версия>.apk
/index.html                      страница каталога для браузера: заставки, загрузка своей на проверку и APK приложения
/crop.js                         окно обрезки под 1920×720 для страницы каталога и страницы модерации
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
      "file": "files/winter-pixel-village.mp4",
      "poster": "posters/winter-pixel-village.jpg",
      "width": 1920,
      "height": 720,
      "duration": 20.0,
      "size": 2786123,
      "sha256": "64 hex-цифры в нижнем регистре",
      "added": "2026-12-03T12:00:00Z",
      "downloads": 12
    },
    {
      "id": "w-7f3a9c2b",
      "type": "image",
      "title": "Мой двор",
      "description": "",
      "tags": ["winter"],
      "file": "files/w-7f3a9c2b.jpg",
      "poster": "posters/w-7f3a9c2b.jpg",
      "width": 1920,
      "height": 720,
      "size": 412345,
      "sha256": "…",
      "added": "2026-12-04T09:30:00Z",
      "downloads": 0
    }
  ]
}
```

- `id` — латиница, цифры и `-`; новым заставкам сервис даёт `w-` и 8 шестнадцатеричных цифр. `id` заставки не
  меняется. Имя файла на магнитоле — `<id>` и расширение из `file`.
- `type`: `video` — живые обои, ролик H.264 1920×720 без звука, по кругу; `image` — картинка 1920×720, `.jpg` или
  `.png`. У картинки нет `duration`.
- Всё описание заставки — теги: `tags` из `tags[].id`, у каждого тега группа из `tagGroups`. Каждая группа — блок
  фильтров, тег без заставок не показывается. Фильтр по нескольким тегам — пересечение. Порядок `tagGroups` и
  `tags` — порядок показа, его задают на странице модерации. `id` тега и группы не меняется при переименовании.
- `added` — время появления в каталоге, UTC. `items` идут от новых к старым — это порядок «Новые».
  «Популярные» — по `downloads` по убыванию, при равенстве — в порядке `items`.
- `downloads` — сколько разных установок приложения и браузеров скачали заставку целиком ([API.md](API.md),
  `POST /api/downloads`). Обновляется не сразу: сервис пересобирает каталог не чаще раза в минуту.
- `size` и `sha256` — для проверки скачанного файла.
- Неизвестные поля клиент пропускает; каталог другого `format` клиент не читает и просит обновиться.

## app/latest.json, format 1

```json
{"format": 1, "versionCode": 1, "versionName": "1.0.0",
 "url": "wallpapers-1.0.0.apk", "size": 123456, "sha256": "…", "notes": "что нового"}
```

`url` — относительно `app/latest.json`.
