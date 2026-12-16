package ru.rainedev.raine.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Notification;
import ru.rainedev.raine.memory.Diary;

/**
 * То, что всплывает в голове само.
 * <p>
 * Свободный момент сам по себе не даёт повода: модель видит «своё время»
 * и чаще выбирает подождать. Человек же живёт потоком мелких напоминаний
 * из ничего: мелькнула мысль, вспомнилось вчерашнее, захотелось глянуть,
 * что там у них. Этот класс ровно это и делает: раз в несколько минут
 * подбрасывает материал порыва — из дневника, закладок, следа дня,
 * несостывшего чувства.
 * <p>
 * Философия та же, что у ToolUsage: код не приказывает. Порыв — фраза
 * «тебе на ум пришло…», без глаголов-заданий. Открыть браузер, написать
 * кому-то, проигнорировать или пойти спать — решает она. Никакого
 * расписания дня здесь нет: ни тихих часов по часам, ни ритма учёбы.
 * Порыв всплывает по её состоянию (скука, чувство, след дня) — а спит
 * она только когда сама уходит через #rest; пока бодрствует, голова
 * работает и ночью.
 */
public final class InnerLife {

    private static final Logger log = LoggerFactory.getLogger(InnerLife.class);

    /** Средний интервал между порывами, мин. Без расписания дня: разброс чистого жребия. */
    private static final int BASE_INTERVAL_MINUTES = 40;

    /** Сколько источников пробуем за один заход. */
    private static final int MAX_SOURCES = 4;

    private final Diary diary;
    private final RecentActivity recentActivity;
    private final EmotionalResidue residue;
    private final Path bookmarksFile;
    private final RandomGenerator random;
    private volatile long nextDue = 0;

    /**
     * Скучно ли ей прямо сейчас. Подключается снаружи (Disposition): скука —
     * это внутренняя погода, а не отдельное состояние InnerLife.
     * <p>
     * Без этого источника в порывах были только дневник, закладки и след дня —
     * то есть прошлое. Живой человек, которому нечего делать, идёт к людям не
     * потому, что вспомнил что-то, а потому что пусто. По умолчанию — false:
     * тесты и сборки без погоды ведут себя как раньше.
     */
    private java.util.function.BooleanSupplier bored = () -> false;

    public void bored(java.util.function.BooleanSupplier bored) {
        this.bored = bored == null ? () -> false : bored;
    }

    /**
     * Часы: и час суток, и «сейчас» берутся отсюда.
     * <p>
     * Раньше здесь стоял LocalTime.now(), и проверки зависели от того, когда
     * их запустили: в тихие часы (01:00–07:00) порыв не рождается вовсе, и
     * тест «порыв должен появиться» падал ночью при зелёном прогоне днём.
     * Как у Mood, NightSleep и DeferredTabs — часы приходят снаружи.
     */
    private final java.time.Clock clock;

    public InnerLife(Diary diary, RecentActivity recentActivity, EmotionalResidue residue,
                     Path bookmarksFile, RandomGenerator random) {
        this(diary, recentActivity, residue, bookmarksFile, random,
                java.time.Clock.systemDefaultZone());
    }

    InnerLife(Diary diary, RecentActivity recentActivity, EmotionalResidue residue,
              Path bookmarksFile, RandomGenerator random, java.time.Clock clock) {
        this.diary = diary;
        this.recentActivity = recentActivity;
        this.residue = residue;
        this.bookmarksFile = bookmarksFile;
        this.random = random;
        this.clock = clock;
    }

    /**
     * Созревшие порывы для reminders-канала LifeLoop. Вызывается циклом
     * при каждом пробуждении; пусто — если время не пришло. Никаких
     * тихих часов по расписанию: пока она бодрствует, мысли приходят
     * и ночью; спит она только по своему #rest.
     */
    public List<Notification> due() {
        long now = clock.millis();
        if (now < nextDue) {
            return List.of();
        }
        scheduleNext(now);
        String impulse = pick();
        if (impulse == null) {
            return List.of();
        }
        log.info("Порыв: {}", impulse);
        remember(impulse);
        return List.of(new Notification(impulse, null, true, true));
    }

    /** Через сколько созреет следующий порыв. */
    public long millisUntilNext() {
        long now = clock.millis();
        return Math.max(0, nextDue - now);
    }

    /** Следующий порыв не раньше: базовый интервал с живым разбросом, без часов суток. */
    private void scheduleNext(long now) {
        long minutes = Math.round(BASE_INTERVAL_MINUTES
                * (0.6 + random.nextDouble() * 0.8));
        nextDue = now + Duration.ofMinutes(Math.max(5, minutes)).toMillis();
    }

    /** Последняя мысль: следующая может зацепиться за неё, как у человека. */
    private volatile String lastImpulse = "";
    /** Сколько раз сегодня всплывало одно и то же — навязчивость. */
    private final java.util.Map<String, Integer> repetition = new java.util.HashMap<>();

    /** Запоминает порыв: основа для цепочек мыслей и навязчивости. */
    private void remember(String impulse) {
        lastImpulse = impulse;
        // head, а не substring: порыв — живой текст с эмодзи, и срез посреди
        // пары оставлял бы непарный суррогат в ключе и в журнале
        String key = ru.rainedev.raine.phone.ControlMarkers.head(impulse, 60);
        int count = repetition.merge(key, 1, Integer::sum);
        if (count >= 2) {
            log.info("Мысль возвращается ({}-й раз): {}", count, key);
        }
        // «день»: за сутки счётчики теряют смысл — чистим при росте
        if (repetition.size() > 50) {
            repetition.clear();
        }
    }

    /** Совместимость со старыми тестами: тихих часов больше нет — порывы
     *  приходят в любое время, когда она бодрствует. */
    static boolean inQuietHours(java.time.LocalTime time) {
        return false;
    }

    /** Совместимость: ритма дня больше нет, интервал всегда нейтральный. */
    static double dayFactor(java.time.LocalTime time) {
        return 1.0;
    }

    /** Один порыв: случайный источник, формулировка — не задание. */
    private String pick() {
        List<String> candidates = new ArrayList<>();

        // скука: то самое «нечего делать, пойду посмотрю, что у людей».
        // Это не команда открыть чат, а состояние, из которого человек сам
        // открывает мессенджер без всякой причины. Ставится первым: у скуки
        // нет содержания, но именно она чаще всего и гонит человека к людям
        if (bored.getAsBoolean()) {
            candidates.add("Nothing's happening and you're restless — that aimless itch where you "
                    + "want something to happen. You could go see what's going on with people: a group "
                    + "you're in, someone you haven't heard from in a while, whatever's lying unread. "
                    + "Or do nothing about it — that's fine too.");
        }

        // сильное несостывшее чувство — самое живое, что есть
        if (residue != null) {
            residue.dominant().ifPresent(feeling -> candidates.add(
                    "The feeling from earlier is still with you: " + feeling.label()
                            + (feeling.why() == null || feeling.why().isBlank() ? "" : " — " + feeling.why())
                            + ". It came up on its own; you might want to sit with it, do something with it, or let it be."));
        }

        // случайная запись дневника — как человеку что-то вспоминается
        try {
            var matches = diary.query(new double[0]);
            if (!matches.isEmpty()) {
                var entry = matches.get(random.nextInt(matches.size())).entry();
                String body = entry.body().strip();
                if (!body.isBlank()) {
                    candidates.add("A memory surfaced on its own: " + firstLine(body)
                            + ". It just came up; whether it leads anywhere is up to you.");
                }
            }
        } catch (RuntimeException ignored) {
            // дневник мог быть занят пересмотром памяти — порыв подождёт
        }

        // закладка браузера — «хотела бы ещё раз это посмотреть»
        for (String bookmark : bookmarks(1)) {
            candidates.add("You remember bookmarking " + bookmark
                    + " the other day. The thought just came up; maybe you'd like to see it again, maybe not.");
        }

        // след дня: то, что она делала сегодня, может продолжиться
        String trace = recentActivity != null ? recentActivity.asPrompt(400) : "";
        if (!trace.isBlank()) {
            // первый факт дня — без маркера списка: «pulls at you: - camoufox_open»
            // читалось как огрызок чужой разметки
            String first = trace.lines().skip(1).findFirst().orElse("").strip();
            if (first.startsWith("- ")) {
                first = first.substring(2).strip();
            }
            candidates.add("Looking back at your day so far, something in it pulls at you: "
                    + first
                    + ". You could pick up where you left off — or do something else entirely.");
        }

        if (candidates.isEmpty()) {
            // мысли не выпадают из ниоткуда монетками: если ничего не нашлось,
            // а в голове что-то было — она может вернуться к тому же
            String last = lastImpulse;
            if (!last.isBlank() && random.nextDouble() < 0.5) {
                return "That same thought is back: " + firstLine(last)
                        + ". It keeps circling; you can sit with it, act on it, or let it go.";
            }
            return null;
        }
        // мысли цепляются друг за друга: в трети случаев новая тянет за
        // последней — так поток сознания течёт, а не рассыпается
        if (!lastImpulse.isBlank() && random.nextDouble() < 0.3) {
            return "Related to what was on your mind a moment ago (" + firstLine(lastImpulse)
                    + "): " + candidates.get(random.nextInt(candidates.size()));
        }
        // кандидатов может быть до пяти (скука, чувство, дневник, закладка, след
        // дня): выбор ограничен MAX_SOURCES только если кандидатов БОЛЬШЕ — но
        // резать надо не хвост списка (след дня добавляется последним и при
        // всех источниках становился недостижимым), а случайно
        if (candidates.size() > MAX_SOURCES) {
            // Fisher–Yates своим генератором: shuffle() хочет java.util.Random,
            // а здесь RandomGenerator (тесты и прод могут дать другой тип)
            for (int i = candidates.size() - 1; i > 0; i--) {
                java.util.Collections.swap(candidates, i, random.nextInt(i + 1));
            }
            return candidates.get(0);
        }
        return candidates.get(random.nextInt(candidates.size()));
    }

    /** Одна закладка: заголовок или адрес. */
    private List<String> bookmarks(int limit) {
        if (bookmarksFile == null || !Files.isRegularFile(bookmarksFile)) {
            return List.of();
        }
        try {
            List<String> lines = Files.readAllLines(bookmarksFile, java.nio.charset.StandardCharsets.UTF_8).stream()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .toList();
            if (lines.isEmpty()) {
                return List.of();
            }
            String line = lines.get(random.nextInt(lines.size()));
            int tab = line.indexOf('\t');
            String title = tab > 0 ? line.substring(0, tab).strip() : "";
            String url = tab > 0 ? line.substring(tab + 1).strip() : line;
            return List.of(title.isEmpty() ? url : title + " (" + url + ")");
        } catch (Exception e) {
            log.debug("Закладки для порыва не прочитались: {}", e.getMessage());
            return List.of();
        }
    }

    /** Первая строка записи дневника — порыв не должен быть простынёй. */
    private static String firstLine(String body) {
        String line = body.lines().findFirst().orElse(body).strip();
        if (line.length() > 160) {
            int cut = 160;
            if (Character.isHighSurrogate(line.charAt(cut - 1))) {
                cut--;
            }
            line = line.substring(0, cut) + "…";
        }
        return line;
    }
}
