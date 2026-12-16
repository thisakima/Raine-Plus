package ru.rainedev.raine.tools;

import it.tdlight.jni.TdApi;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.telegram.Telegram;

/**
 * Коробка с мемами: картинки и гифки, которые она где-то увидела и сохранила,
 * чтобы потом кинуть друзьям.
 * <p>
 * Живой человек не форвардит мемы только в момент, когда увидел: он их
 * складывает и кидает потом, к месту. Без этого она может лишь форвардить
 * из того чата, который открыт прямо сейчас.
 * <p>
 * Что сохранять — решает ОНА. Код не отбирает «смешное» сам: он только
 * кладёт файл и хранит описание, чтобы позже можно было найти нужный.
 */
public final class MemeLibrary {

    private static final Logger log = LoggerFactory.getLogger(MemeLibrary.class);

    /** Больше уже тяжело листать и дорого хранить. */
    private static final int MAX_MEMES = 120;

    private final Path dir;
    private final Path index;
    private final Telegram telegram;
    private final java.util.function.Function<Path, String> describer;

    /** filename -> описание. Порядок важен: старые вытесняются первыми. */
    private final Map<String, String> entries = new LinkedHashMap<>();

    public MemeLibrary(Path dir, Telegram telegram, java.util.function.Function<Path, String> describer) {
        this.dir = dir;
        this.index = dir.resolve("index.txt");
        this.telegram = telegram;
        this.describer = describer;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            log.warn("Не удалось создать папку мемов: {}", e.getMessage());
        }
        load();
    }

    /**
     * Сохраняет вложение сообщения в коробку.
     *
     * @return имя файла или пустая строка, если сохранить не вышло
     */
    public String save(long chatId, long messageId) {
        TdApi.Message message = telegram.message(chatId, messageId).orElse(null);
        if (message == null) {
            return "";
        }
        Integer fileId = mediaFileId(message.content);
        if (fileId == null) {
            return "";
        }
        Path downloaded = telegram.download(fileId).orElse(null);
        if (downloaded == null || !Files.exists(downloaded)) {
            return "";
        }
        String extension = extensionOf(downloaded, message.content);
        // два сохранения в одну миллисекунду иначе перезаписали бы друг друга
        String name = System.currentTimeMillis() + "-"
                + java.util.UUID.randomUUID().toString().substring(0, 8) + extension;
        try {
            Path target = dir.resolve(name);
            Files.copy(downloaded, target, StandardCopyOption.REPLACE_EXISTING);
            String description = "";
            try {
                // Гифка/видео/стикер — не картинка для зрения: описывать сам
                // mp4/webm бессмысленно (модель ответит отказом). Берём
                // миниатюру — она и есть кадр мема.
                Path describeSource = target;
                Integer previewId = previewFileId(message.content);
                if (previewId != null && !previewId.equals(fileId)) {
                    Path preview = telegram.download(previewId).orElse(null);
                    if (preview != null && Files.exists(preview)) {
                        describeSource = preview;
                    }
                }
                description = describer.apply(describeSource);
            } catch (RuntimeException e) {
                log.debug("Не удалось описать мем: {}", e.getMessage());
            }
            // Вытесненные файлы удаляем только после успешной записи индекса:
            // раньше файл исчезал до persist(), и если индекс не записался,
            // старые мемы пропадали из памяти и с диска, а новый всё равно
            // откатывался — коробка теряла две записи вместо одной.
            List<Map.Entry<String, String>> before;
            Map<String, String> evicted = new LinkedHashMap<>();
            synchronized (entries) {
                before = entries.entrySet().stream()
                        .map(e -> Map.entry(e.getKey(), e.getValue())).toList();
                // describer — функция снаружи: null означает «не описала»,
                // а не повод падать уже после успешного копирования файла
                entries.put(name, description == null ? "" : description.strip());
                while (entries.size() > MAX_MEMES) {
                    var oldest = entries.entrySet().iterator().next();
                    entries.remove(oldest.getKey());
                    evicted.put(oldest.getKey(), oldest.getValue());
                }
                if (!persist()) {
                    // Индекс не записался: после рестарта файл станет «сиротой»
                    // и будет удалён. Честнее убрать его сразу и сказать, что не
                    // вышло, чем пообещать сохранение, которого не будет.
                    // Вытесненные возвращаем на место — их файлы ещё целы.
                    entries.clear();
                    before.forEach(e -> entries.put(e.getKey(), e.getValue()));
                    try {
                        Files.deleteIfExists(target);
                    } catch (IOException ignored) { }
                    return "";
                }
            }
            // Индекс уже знает о вытеснении — теперь можно убирать старые файлы.
            for (String old : evicted.keySet()) {
                try {
                    Files.deleteIfExists(dir.resolve(old));
                } catch (IOException ignored) { }
            }
            log.info("Мем сохранён: {}", name);
            return name;
        } catch (IOException e) {
            log.warn("Не удалось сохранить мем: {}", e.getMessage());
            return "";
        }
    }

    /** Список коробки с описаниями — по ним она выбирает, что кинуть. */
    public String list() {
        List<Map.Entry<String, String>> snapshot;
        synchronized (entries) {
            snapshot = new ArrayList<>(entries.entrySet());
        }
        if (snapshot.isEmpty()) {
            return "Your meme box is empty. Save something with #save_meme when you see a funny "
                    + "picture or gif in a channel or chat.";
        }
        // свежие сверху: их чаще всего и кидают
        java.util.Collections.reverse(snapshot);
        StringBuilder out = new StringBuilder("<meme_box count=\"")
                .append(snapshot.size()).append("\">\n");
        for (var e : snapshot) {
            out.append("<meme filename=\"")
                    .append(ru.rainedev.raine.phone.ControlMarkers.attr(e.getKey())).append('"');
            String desc = e.getValue();
            if (desc == null || desc.isBlank()) {
                out.append(" />\n");
            } else {
                String oneLine = desc.replace('\n', ' ').replace('\r', ' ').strip();
                // по кодовым точкам: substring режет эмодзи пополам
                oneLine = ru.rainedev.raine.phone.ControlMarkers.cut(oneLine, 200);
                // описание приходит от модели зрения: это чужой текст,
                // угловые скобки не должны ломать разметку коробки
                out.append('>').append(ru.rainedev.raine.phone.ControlMarkers.sanitize(oneLine))
                        .append("</meme>\n");
            }
        }
        return out.append("</meme_box>\nSend a picture with #send_telegram_message using photo_filename; "
                + "a gif or video from the box — using video_filename.").toString();
    }

    public Path resolve(String filename) {
        // имя приходит от модели: «../» или абсолютный путь вывели бы за
        // пределы коробки мемов — наружу отдаются только её файлы
        // базу нормализуем тоже: «.» и хвостовые разделители в настройке
        // иначе ломали бы startsWith, и все мемы выглядели бы «не найденными»
        Path base = dir.toAbsolutePath().normalize();
        Path p = base.resolve(filename).normalize();
        // сам каталог (filename = "" или ".") — тоже отказ, а не «пропуск».
        // getParent() бывает null, если путь нормализовался в корень ФС
        // (filename="/"): тогда getParent().startsWith — NPE
        Path parent = p.getParent();
        if (p.equals(base) || parent == null || !parent.startsWith(base)) {
            return null;
        }
        // наружу отдаются только сохранённые мемы: index.txt и случайные
        // файлы в каталоге — не «выбор из коробки» (по ним утекал индекс)
        String name = p.getFileName().toString();
        synchronized (entries) {
            if (!entries.containsKey(name)) {
                return null;
            }
        }
        return Files.isRegularFile(p) ? p : null;
    }

    public boolean isEmpty() {
        synchronized (entries) {
            return entries.isEmpty();
        }
    }

    /** Какой файл сообщения считать картинкой/гифкой/видео, пригодной для мемов. */
    private static Integer mediaFileId(TdApi.MessageContent content) {
        if (content instanceof TdApi.MessagePhoto photo && photo.photo != null
                && photo.photo.sizes != null && photo.photo.sizes.length > 0) {
            // последний размер бывает null (элементы массивов TDLib опциональны):
            // без перебора вниз сохранение мема падало NPE
            for (int i = photo.photo.sizes.length - 1; i >= 0; i--) {
                if (photo.photo.sizes[i] != null && photo.photo.sizes[i].photo != null) {
                    return photo.photo.sizes[i].photo.id;
                }
            }
            return null;
        }
        if (content instanceof TdApi.MessageAnimation anim && anim.animation != null) {
            if (anim.animation.animation != null) {
                return anim.animation.animation.id;
            }
            // у миниатюры может не быть файла: TdApi.Thumbnail.file — отдельное
            // поле, и TDLib отдаёт его пустым, пока превью не сгенерировано.
            // Прямое обращение к .file.id падало NPE на первом же таком меме
            return anim.animation.thumbnail != null && anim.animation.thumbnail.file != null
                    ? anim.animation.thumbnail.file.id : null;
        }
        if (content instanceof TdApi.MessageSticker sticker && sticker.sticker != null
                && sticker.sticker.sticker != null) {
            return sticker.sticker.sticker.id;
        }
        if (content instanceof TdApi.MessageVideo video && video.video != null) {
            // Video.video — TdApi.File, а не InputFile: .id — локальный файл
            if (video.video.video != null) {
                return video.video.video.id;
            }
            // fallback to thumbnail
            if (video.video.thumbnail != null && video.video.thumbnail.file != null) {
                return video.video.thumbnail.file.id;
            }
        }
        return null;
    }

    /** Миниатюра для описания: у видео/гифок/стикеров она — картинка, а сам файл нет. */
    private static Integer previewFileId(TdApi.MessageContent content) {
        if (content instanceof TdApi.MessageAnimation anim && anim.animation != null
                && anim.animation.thumbnail != null && anim.animation.thumbnail.file != null) {
            return anim.animation.thumbnail.file.id;
        }
        if (content instanceof TdApi.MessageVideo video && video.video != null
                && video.video.thumbnail != null && video.video.thumbnail.file != null) {
            return video.video.thumbnail.file.id;
        }
        if (content instanceof TdApi.MessageSticker sticker && sticker.sticker != null
                && sticker.sticker.thumbnail != null && sticker.sticker.thumbnail.file != null) {
            return sticker.sticker.thumbnail.file.id;
        }
        return null;
    }

    private static String extensionOf(Path file, TdApi.MessageContent content) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            return name.substring(dot);
        }
        if (content instanceof TdApi.MessageVideo) {
            return ".mp4";
        }
        if (content instanceof TdApi.MessageAnimation) {
            return ".mp4";
        }
        return ".jpg";
    }

    private void load() {
        if (!Files.exists(index)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(index, StandardCharsets.UTF_8)) {
                int sep = line.indexOf('\t');
                if (sep <= 0) {
                    continue;
                }
                String name = line.substring(0, sep);
                String desc = line.substring(sep + 1);
                if (Files.exists(dir.resolve(name))) {
                    entries.put(name, desc);
                }
            }
            reconcileOrphans();
            log.info("Коробка мемов: {} шт.", entries.size());
        } catch (IOException e) {
            log.warn("Не удалось прочитать индекс мемов: {}", e.getMessage());
        }
    }

    /**
     * Файл без записи в индексе — сирота после сбоя между копированием и
     * persist(): выселение по MAX_MEMES его не видит, и он лежал бы вечно.
     * <p>
     * Но пустой индекс при непустой папке — это почти наверняка не «все
     * сироты», а обрезанный или недописанный индекс: удалять тогда всё
     * значило бы стереть коробку из-за одного сбоя записи. В этом случае
     * файлы остаются, а сиротами займёмся, когда индекс снова наполнится.
     */
    private void reconcileOrphans() {
        try (var files = Files.list(dir)) {
            var names = files.filter(java.nio.file.Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> !name.equals("index.txt"))
                    .toList();
            if (entries.isEmpty() && !names.isEmpty()) {
                log.warn("Индекс мемов пуст, а файлов {} — не трогаю их: возможно, индекс обрезан", names.size());
                return;
            }
            for (String name : names) {
                if (entries.containsKey(name)) {
                    continue;
                }
                try {
                    Files.deleteIfExists(dir.resolve(name));
                    log.debug("Сирота в коробке мемов удалена: {}", name);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            log.debug("Сверка коробки мемов не удалась: {}", e.getMessage());
        }
    }

    private boolean persist() {
        try {
            StringBuilder out = new StringBuilder();
            // Снимок и запись — под одним монитором: два перекрывшихся save()
            // иначе могли записать старый снимок поверх нового и потерять
            // запись в индексе (а с ней и файл при следующей сверке).
            synchronized (entries) {
                for (var e : entries.entrySet()) {
                    out.append(e.getKey()).append('\t')
                            // \r readLine считает границей строки — экранируем
                            // так же, как \n и \t
                            .append(e.getValue().replace('\n', ' ').replace('\r', ' ').replace('\t', ' '))
                            .append('\n');
                }
                ru.rainedev.raine.storage.AtomicFiles.writeString(index, out.toString());
            }
            return true;
        } catch (IOException e) {
            log.warn("Не удалось сохранить индекс мемов: {}", e.getMessage());
            return false;
        }
    }
}
