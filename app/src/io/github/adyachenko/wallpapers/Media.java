package io.github.adyachenko.wallpapers;

import java.util.ArrayList;
import java.util.List;

/** A video or a picture on the head unit (MediaStore), to upload. */
final class Media {
    final long id;
    final boolean video;
    final String name;
    final String mime;
    final long size;
    /** Seconds since 1970, when it came to the media store. */
    final long added;
    /** Seconds; 0 for a picture or when unknown. */
    final double seconds;
    final int width;
    final int height;

    Media(long id, boolean video, String name, String mime, long size, long added, double seconds, int width,
            int height) {
        this.id = id;
        this.video = video;
        this.name = name;
        this.mime = mime;
        this.size = size;
        this.added = added;
        this.seconds = seconds;
        this.width = width;
        this.height = height;
    }

    /** Why the service will not take it; empty when it will ({@link Api#problems}). */
    List<String> problems() {
        return Api.problems(mime, size, seconds, width, height);
    }

    /** Videos and pictures together, newest first, at most {@code limit}; each list newest first already. */
    static List<Media> newestFirst(List<Media> videos, List<Media> pictures, int limit) {
        List<Media> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (out.size() < limit && (i < videos.size() || j < pictures.size())) {
            if (j >= pictures.size() || i < videos.size() && videos.get(i).added >= pictures.get(j).added) {
                out.add(videos.get(i++));
            } else {
                out.add(pictures.get(j++));
            }
        }
        return out;
    }
}
