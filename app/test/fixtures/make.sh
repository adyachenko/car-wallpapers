#!/bin/bash
# Rebuilds the test catalog: small 1920x720 videos and pictures from ffmpeg's test sources, their posters and
# catalog.json (format 3) with the real size and sha256, plus app/latest.json of version 1. test.sh reads them;
# test/serve.py serves them.
#   test/fixtures/make.sh
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p files posters app
rm -f files/* posters/*.jpg

# id|lavfi source|seconds|crf
VIDEOS=(
  "winter-snowfield|cellauto=rule=18:s=1920x720:rate=30,format=yuv420p|6|40"
  "winter-aurora|gradients=s=1920x720:speed=0.02:n=4:r=30,format=yuv420p|6|36"
  "city-night-grid|testsrc2=s=1920x720:r=30,hue=s=0.4,format=yuv420p|6|36"
  "city-neon-life|life=s=480x180:mold=10:r=30:ratio=0.1:death_color=#c040ff:life_color=#40e0ff,scale=1920:720:flags=neighbor,format=yuv420p|6|40"
  "nature-mandelbrot|mandelbrot=s=1920x720:r=30,format=yuv420p|6|40"
  "nature-sea-big|testsrc2=s=1920x720:r=30,noise=alls=12:allf=t,format=yuv420p|8|32"
)
for v in "${VIDEOS[@]}"; do
  IFS='|' read -r id src sec crf <<< "$v"
  ffmpeg -loglevel error -y -f lavfi -i "$src" -t "$sec" -c:v libx264 -preset veryfast -crf "$crf" \
      -movflags +faststart -an "files/$id.mp4"
  ffmpeg -loglevel error -y -ss 1 -i "files/$id.mp4" -frames:v 1 -vf scale=960:360 -q:v 4 "posters/$id.jpg"
done

# file|lavfi source: one frame of it
PICTURES=(
  "winter-dusk.jpg|gradients=s=1920x720:n=3:seed=7:c0=#1a2340:c1=#5a6fa8:c2=#e8c66a"
  "w-0c1a7e5b.jpg|mandelbrot=s=1920x720:start_scale=0.4:inner=period"
  "nature-cells.png|life=s=480x180:mold=20:ratio=0.3:life_color=#5cc98a:death_color=#123018,scale=1920:720:flags=neighbor"
)
for p in "${PICTURES[@]}"; do
  IFS='|' read -r file src <<< "$p"
  ffmpeg -loglevel error -y -f lavfi -i "$src" -frames:v 1 -q:v 3 "files/$file"
  ffmpeg -loglevel error -y -i "files/$file" -vf scale=960:360 -q:v 4 "posters/${file%.*}.jpg"
done

python3 -I - <<'PY'
import hashlib, json, subprocess
# id: file, title, description, tags (season first), downloads; newest first
meta = [
  ("winter-dusk", "winter-dusk.jpg", "Зимние сумерки", "Градиент от ночной синевы к закатному золоту.",
   ["winter", "abstract", "night"], 3),
  ("w-0c1a7e5b", "w-0c1a7e5b.jpg", "Огни города", "Фрактал в цветах ночного города.",
   ["city", "abstract", "night"], 0),
  ("nature-cells", "nature-cells.png", "Зелёные клетки", "Игра «Жизнь» зелёным по тёмному, картинка в png.",
   ["nature", "pixel-art", "day"], 9),
  ("winter-snowfield", "winter-snowfield.mp4", "Снежное поле",
   "Клеточный автомат рисует сугробы, которые медленно сползают вниз.", ["winter", "pixel-art", "snowfall", "night"],
   12),
  ("winter-aurora", "winter-aurora.mp4", "Северное сияние", "Плавные переливы цвета, как сияние над тундрой.",
   ["winter", "abstract", "night"], 3),
  ("city-night-grid", "city-night-grid.mp4", "Ночная сетка",
   "Тестовая таблица в приглушённых цветах: город после полуночи.", ["city", "abstract", "night"], 0),
  ("city-neon-life", "city-neon-life.mp4", "Неоновая жизнь", "Игра «Жизнь» неоновыми клетками, крупный пиксель.",
   ["city", "pixel-art", "night"], 27),
  ("nature-mandelbrot", "nature-mandelbrot.mp4", "Фрактальный лес", "Множество Мандельброта в бесконечном приближении.",
   ["nature", "abstract", "day"], 1),
  ("nature-sea-big", "nature-sea-big.mp4", "Шумное море", "Крупный файл с шумом — на нём видно прогресс скачивания.",
   ["nature", "realistic", "day"], 0),
]
items = []
for n, (iid, file, title, desc, tags, downloads) in enumerate(meta):
    path = f"files/{file}"
    data = open(path, "rb").read()
    video = file.endswith(".mp4")
    item = {"id": iid, "type": "video" if video else "image", "title": title, "description": desc, "tags": tags,
            "file": path, "poster": f"posters/{iid}.jpg", "width": 1920, "height": 720}
    if video:
        item["duration"] = round(float(subprocess.check_output(
            ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path]).decode()), 1)
    item.update({"size": len(data), "sha256": hashlib.sha256(data).hexdigest(),
                 "added": f"2026-12-{12 - n:02d}T12:00:00Z", "downloads": downloads})
    items.append(item)
catalog = {
  "format": 3, "updated": "2026-12-03T12:00:00Z",
  "tagGroups": [{"id": "season", "title": "Сезон"}, {"id": "style", "title": "Стиль"}, {"id": "time", "title": "Время суток"},
                {"id": "plot", "title": "Сюжет"}],
  "tags": [{"id": "winter", "title": "Зима", "group": "season"}, {"id": "city", "title": "Город", "group": "season"},
           {"id": "nature", "title": "Природа", "group": "season"},
           {"id": "pixel-art", "title": "Пиксель-арт", "group": "style"},
           {"id": "abstract", "title": "Абстракция", "group": "style"},
           {"id": "realistic", "title": "Реализм", "group": "style"},
           {"id": "night", "title": "Ночь", "group": "time"},
           {"id": "day", "title": "День", "group": "time"},
           {"id": "snowfall", "title": "Снегопад", "group": "plot"}],
  "items": items,
}
with open("catalog.json", "w", encoding="utf-8") as f:
    json.dump(catalog, f, ensure_ascii=False, indent=2)
    f.write("\n")
with open("app/latest.json", "w", encoding="utf-8") as f:
    json.dump({"format": 1, "versionCode": 1, "versionName": "1.0.0", "url": "wallpapers-1.0.0.apk",
               "size": 1, "sha256": "0" * 64, "notes": "тестовая запись"}, f, ensure_ascii=False, indent=2)
    f.write("\n")
PY
ls -l files posters
