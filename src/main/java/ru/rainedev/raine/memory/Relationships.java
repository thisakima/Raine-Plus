package ru.rainedev.raine.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Отношения с конкретными людьми: близость, охлаждение, заметки о человеке.
 * <p>
 * Живой человек не общается со всеми одинаково. С одним можно материться
 * и слать войсы, с другим — держаться официально, третьего она вообще
 * недолюбливает после ссоры. И она ПОМНИТ мелочи про людей: кличку кота,
 * любимую игру, ту шутку из прошлого месяца.
 * <p>
 * Важно: оценки ставит МОДЕЛЬ, а не код. Код только хранит и подмешивает.
 * Она сама решает через #note_about_person, кто ей близок, кто надоел,
 * и что про кого запомнить. Никаких заготовленных фраз — только её слова.
 */
public final class Relationships {

    private static final Logger log = LoggerFactory.getLogger(Relationships.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Сколько заметок хранить на человека: больше — шум в контексте. */
    private static final int MAX_NOTES = 12;

    private final Path file;
    private final java.time.Clock clock;
    private final Map<Long, Person> people = new ConcurrentHashMap<>();
    /** Файл не прочитался целиком: перезапись стёрла бы все отношения. */
    private volatile boolean loadFailed;
    /** Строки, которые не разобрались (битый ключ/значение): возвращаем их
     *  в файл как есть, пока человека не тронули заново. */
    private final Map<String, JsonNode> unparsed = new java.util.LinkedHashMap<>();

    /**
     * Сколько времени причина ссоры остаётся «на языке» после остывания.
     * Раньше 72 часа: модель читала это каждый момент и держала обиду
     * живой. Теперь фактически сразу забывается — человек из её круга
     * так и живёт: поругались, поржали, дальше пошли. Окно в пять минут
     * нужно лишь чтобы одна и та же ссора не всплыла дважды подряд
     * внутри одного разговора по свежему файлу.
     */
    private static final long RESURFACE_WINDOW_MS = 5L * 60 * 1000;

    /**
     * Через сколько дней молчания близость начинает таять. Месяц — это ещё
     * «просто были заняты»; дольше — люди понемногу расходятся, и это
     * нормально. Раньше близость не менялась вовсе, хотя обещала «падать
     * от времени»: подруга полугодовой давности оставалась «very close».
     */
    private static final long INTIMACY_GRACE_DAYS = 21;

    /** Дней на один балл. Медленно: дружба не испаряется за месяц тишины. */
    private static final long INTIMACY_DECAY_DAYS_PER_POINT = 3;

    public static final class Person {
        long userId;
        /** Поля читают панель и цикл с разных потоков без общего лока:
         *  volatile нужен, чтобы они видели свежие значения, а не кэш. */
        volatile String name = "";
        /** 0..100: насколько близки. Растёт от общения, падает от времени. */
        volatile int intimacy;
        /** До какого времени она холодна (эпоха мс). 0 = не в обиде. */
        volatile long coldUntil;
        /** Из-за чего обиделась, её словами. Живёт дольше самой обиды. */
        volatile String coldReason = "";
        /** Когда обиделась (эпоха мс). 0 = не в обиде. */
        volatile long coldAt;
        /** Заметки, которые ОНА сама решила запомнить. */
        final List<String> notes = new ArrayList<>();
        /** Мутации идут под монитором Relationships; чтение из UI — под этим локом. */
        final Object lock = new Object();
        volatile long lastInteraction;
        /**
         * Пол: "f", "m" или "" если неизвестно. Определяет ОНА САМА по тому,
         * как человек пишет (окончания глаголов, местоимения, упоминания себя),
         * а не по имени или аватарке. Ставит через #note_about_person, обновляет
         * когда замечает новый сигнал. Код сюда ничего не подставляет — иначе
         * «Никита» и «Саша» превращались бы в женщин, а никнейм @dark_lord666
         * считался бы мужским.
         */
        volatile String gender = "";

        // Public getters for Web UI
        public long userId() { return userId; }
        public String name() { return name; }
        public int intimacy() { return intimacy; }
        public long coldUntil() { return coldUntil; }
        public List<String> notes() { synchronized (lock) { return List.copyOf(notes); } }
        public long lastInteraction() { return lastInteraction; }
        public String gender() { return gender; }
    }


    public Map<Long, Person> people() {
        return java.util.Collections.unmodifiableMap(people);
    }

    public Person person(long userId) {
        return people.get(userId);
    }

    public Relationships(Path file) {
        this(file, java.time.Clock.systemUTC());
    }

    Relationships(Path file, java.time.Clock clock) {
        this.file = file;
        this.clock = clock;
        // Каталог создаём сразу: отложенная запись не должна воскрешать
        // удалённый каталог (в тестах @TempDir уже не существует, а поток
        // debounce просыпался через 10 с и создавал его заново).
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
        } catch (IOException e) {
            log.warn("Не удалось создать каталог отношений: {}", e.getMessage());
        }
        load();
    }

    /**
     * Отметить контакт и имя. Число сообщений и пауза сами по себе не меняют
     * близость: её оценка обновляется только через осмысленную заметку модели.
     *
     * @param userId          кого
     * @param name            имя
     * @param isDm            true если это личка
     * @param addressedToHer  true если сообщение адресовано ей (ответ, упоминание, личка)
     */
    public synchronized void touch(long userId, String name, boolean isDm, boolean addressedToHer) {
        Person p = people.computeIfAbsent(userId, k -> {
            Person np = new Person();
            np.userId = k;
            return np;
        });
        if (name != null && !name.isBlank()) {
            p.name = name;
        }

        long now = clock.millis();
        // Message volume and silence alone do not establish emotional closeness.
        if (addressedToHer || isDm) p.lastInteraction = now;
        persist();
    }

    /** Старый оверлод для совместимости — считаем как группу без адресации. */
    public void touch(long userId, String name) {
        touch(userId, name, false, false);
    }

    /**
     * Модель сама решила записать что-то о человеке. Это её решение,
     * её формулировка — код не подсказывает, что запоминать.
     *
     * @param gender "f", "m" или пусто — то, что она сама определила по тому,
     *               как человек пишет. Пустая строка означает «не передавать
     *               старое значение», и поле не затирается.
     */
    public synchronized void note(long userId, String name, String text, String feeling, String gender) {
        note(userId, name, text, feeling, gender, null);
    }

    public synchronized void note(long userId, String name, String text, String feeling, String gender, Integer closeness) {
        Person p = people.computeIfAbsent(userId, k -> {
            Person np = new Person();
            np.userId = k;
            return np;
        });
        if (name != null && !name.isBlank()) {
            p.name = name;
        }
        if (text != null && !text.isBlank() && !"cold".equalsIgnoreCase(feeling)) {
            synchronized (p.lock) {
                p.notes.add(text.strip());
                while (p.notes.size() > MAX_NOTES) {
                    p.notes.remove(0);
                }
            }
        }
        if ("warm".equalsIgnoreCase(feeling)) {
            // помирились — заметки о ссоре больше не нужны: иначе она
            // всплывёт в контексте любой ценой и разговор снова холодный
            String quarrel = p.coldReason;
            if (quarrel != null && !quarrel.isBlank()) {
                synchronized (p.lock) {
                    p.notes.removeIf(quarrel::equals);
                }
            }
        }
        if ("cold".equalsIgnoreCase(feeling)) {
            // Она не дуется часами. Холодность — минуты, не часы: вспыхнула,
            // высказалась, отпустила. Никакого минуса близости за обычную
            // ссору — иначе каждая перепалка крадёт отношения, а живые
            // подруги орут друг на друга и остаются подругами.
            p.coldUntil = clock.millis() + 10L * 60 * 1000;
            p.coldAt = clock.millis();
            p.coldReason = text == null ? "" : text.strip();
        } else if ("warm".equalsIgnoreCase(feeling)) {
            p.intimacy = Math.min(100, p.intimacy + 8);
            p.coldUntil = 0;
            // помирились — старое больше не всплывает
            p.coldReason = "";
            p.coldAt = 0;
        }
        if (closeness != null) p.intimacy = Math.clamp(closeness, 0, 100);
        if (gender != null && !gender.isBlank()) {
            String normalized = normalizeGender(gender);
            if (!normalized.isEmpty()) {
                p.gender = normalized;
            }
        }
        p.lastInteraction = clock.millis();
        persist();
        log.info("Заметка о {} ({}): {} ({})", p.name,
                p.gender.isEmpty() ? "?" : p.gender, text, feeling);
    }

    /** Привычный оверлод, чтобы старые вызовы не ломали сборку. */
    public void note(long userId, String name, String text, String feeling) {
        note(userId, name, text, feeling, "");
    }

    /**
     * Пол собеседника, который она сама определила. Возвращает "f", "m" или "",
     * если она его ещё не определила. Используется {@code MessageFormatter} как
     * {@code genderOf} — атрибут {@code gender="female"} на сообщениях появляется
     * только когда ОНА так решила, а не когда имя об этом догадалось.
     */
    public String genderOf(long userId) {
        Person p = people.get(userId);
        return p == null ? "" : p.gender;
    }

    /**
     * Близость с учётом тишины. Оценку ставит она сама через заметку, но
     * время идёт и без неё: с человеком, с которым не разговаривали полгода,
     * уже не «very close» — просто давний знакомый.
     * <p>
     * Близкие при этом не обнуляются: настоящая дружба не стирается от
     * месяца тишины, она становится тише. Поэтому у близких есть дно,
     * ниже которого близость не опускается.
     */
    static int decayedIntimacy(int intimacy, long lastInteraction, long now) {
        if (lastInteraction <= 0) {
            return intimacy;
        }
        long days = (now - lastInteraction) / 86_400_000L;
        if (days <= INTIMACY_GRACE_DAYS) {
            return intimacy;
        }
        long lost = (days - INTIMACY_GRACE_DAYS) / INTIMACY_DECAY_DAYS_PER_POINT;
        // настоящие друзья не съезжают до «знакомых»: близость становится тише,
        // но остаётся дружбой — как у людей, которые полгода не писали и всё равно свои
        int floor = intimacy >= 55 ? 55 : 0;
        return (int) Math.max(floor, intimacy - lost);
    }

    /** Текущая близость с человеком с учётом времени; 0 — незнакомы. */
    public int intimacyOf(long userId) {
        Person p = people.get(userId);
        return p == null ? 0 : decayedIntimacy(p.intimacy, p.lastInteraction, clock.millis());
    }

    private static String normalizeGender(String value) {
        if (value == null) {
            return "";
        }
        String v = value.strip().toLowerCase(java.util.Locale.ROOT);
        if (v.equals("f") || v.equals("female") || v.equals("woman")
                || v.equals("женский") || v.equals("жен") || v.equals("она")) {
            return "f";
        }
        if (v.equals("m") || v.equals("male") || v.equals("man")
                || v.equals("мужской") || v.equals("муж") || v.equals("он")) {
            return "m";
        }
        return "";
    }

    /**
     * Контекст о человеке для промпта. Факты, а не предписания: код
     * сообщает уровень близости и её собственные заметки, а как себя
     * вести — решает модель.
     */
    public synchronized String contextFor(long userId) {
        Person p = people.get(userId);
        if (p == null) {
            return "";
        }
        StringBuilder out = new StringBuilder("<about_this_person>\n");
        if (!p.name.isEmpty()) {
            out.append("Name: ").append(p.name).append('\n');
        }
        long now = clock.millis();
        int intimacy = decayedIntimacy(p.intimacy, p.lastInteraction, now);
        out.append("Stored relationship estimate: ").append(describeIntimacy(intimacy))
                .append(". This is approximate; use the actual history and notes.\n");
        if (p.coldUntil > now) {
            out.append("Recent tension recorded. The latest exchange may have changed things.\n");
            if (!p.coldReason.isEmpty()) {
                out.append("What got to you: ").append(p.coldReason).append('\n');
            }
        } else if (!p.coldReason.isEmpty()) {
            // остыла: холодность прошла, но ссору ещё несколько минут не
            // забываем — ровно чтобы не разжечь её заново в том же разговоре.
            // Окно считается от конца холодности, а не от вспышки: пока
            // холодность идёт, сюда управление не доходит, и окно от вспышки
            // оказывалось уже позади — ветка не срабатывала никогда
            long since = now - p.coldUntil;
            if (since < RESURFACE_WINDOW_MS) {
                out.append("Earlier tension (past note only): ").append(p.coldReason).append('\n');
            } else {
                // прошло и это окно — отпускаем и перестаём показывать.
                // Забыть надо и на диске: иначе после перезапуска старая
                // обида снова всплывёт из файла и будет «отпущена» заново.
                // Старые версии клали текст ссоры и в notes — его тоже
                // убираем, иначе он всплывал бы в контексте вечно.
                if (!p.coldReason.isEmpty()) {
                    String stale = p.coldReason;
                    // notes() отдаёт копию под этим же локом (панель читает с
                    // другого потока): removeIf без него — запись в ArrayList
                    // во время чужого copyOf, то есть редкий ConcurrentModificationException
                    synchronized (p.lock) {
                        p.notes.removeIf(stale::equals);
                    }
                }
                p.coldReason = "";
                p.coldAt = 0;
                persist();
            }
        }
        if (!p.notes.isEmpty()) {
            out.append("Past notes about them:\n");
            for (String n : p.notes) {
                out.append("  - ").append(n).append('\n');
            }
        }
        if (!p.gender.isEmpty()) {
            out.append("Their gender (as you determined it yourself): ")
                    .append("f".equals(p.gender) ? "female" : "male").append('\n');
        } else {
            out.append("Their gender: you haven't figured it out yet. Use neutral forms when unsure.\n");
        }
        if (intimacy >= 55 && p.lastInteraction > 0) {
            long quietDays = (clock.millis() - p.lastInteraction) / 86_400_000L;
            if (quietDays >= 5) {
                out.append("Last recorded interaction was about ").append(quietDays).append(" days ago.\n");
            }
        }
        out.append("</about_this_person>\n");
        return out.toString();
    }

    /**
     * Короткая выжимка о людях, которые уже писали в группе. Нужна, чтобы
     * она приносила в чат то, что знает о собеседниках, а не реагировала
     * на последнюю реплику как незнакомец. Без неё в группах она «фоновый
     * шум»: помнит всё в базе, но не видит этого в контексте.
     *
     * @param speakers id всех, кто писал в последнем окне истории
     * @param skipId   последний говорящий — о нём отдельный блок, не дублируем
     */
    public synchronized String groupContextFor(List<Long> speakers, long skipId) {
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (long id : speakers) {
            if (id == skipId || shown >= 8) continue;
            Person p = people.get(id);
            if (p == null) continue;
            if (p.notes.isEmpty() && p.intimacy < 10 && p.coldUntil <= clock.millis()) {
                continue;
            }
            if (out.length() > 0) out.append('\n');
            out.append("- ").append(p.name.isEmpty() ? String.valueOf(id) : p.name)
                    .append(" (id ").append(id).append("): ")
                    .append(describeIntimacy(decayedIntimacy(p.intimacy, p.lastInteraction, clock.millis()))
                            .split(" - ")[0]);
            if (p.coldUntil > clock.millis()) out.append(", recent tension recorded");
            if (!p.notes.isEmpty()) {
                out.append(", you noted: ");
                int first = Math.max(0, p.notes.size() - 2);
                for (int i = first; i < p.notes.size(); i++) {
                    if (i > first) out.append("; ");
                    String note = p.notes.get(i);
                    // head, а не substring: заметку писала она сама, и эмодзи
                    // на границе среза оставлял бы непарный суррогат в промпте
                    out.append(note.length() > 100
                            ? ru.rainedev.raine.phone.ControlMarkers.head(note, 100) + "..." : note);
                }
            }
            shown++;
        }
        return out.toString();
    }

    private static String describeIntimacy(int intimacy) {
        if (intimacy >= 80) return "very close";
        if (intimacy >= 55) return "friends";
        if (intimacy >= 30) return "acquaintances";
        if (intimacy >= 10) return "limited familiarity";
        return "not enough evidence of closeness";
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
            // Пустой/пробельный файл (ручная правка, оборванная запись) даёт
            // null, а не исключение: без этой проверки root.properties()
            // ронял конструктор Relationships и вместе с ним весь запуск.
            if (root == null) {
                // Пустой файл — это не потеря данных: начинаем с чистого.
                log.warn("Файл отношений {} пуст — начинаю с пустых", file);
                return;
            }
            if (!root.isObject()) {
                // А массив или строка — чужие данные, которые нельзя затирать.
                log.warn("Файл отношений {} не JSON-объект — не перезаписываю его", file);
                loadFailed = true;
                return;
            }
            root.properties().forEach(entry -> {
                try {
                    long id = Long.parseLong(entry.getKey());
                    JsonNode v = entry.getValue();
                    // path() на скаляре/массиве не бросает исключения и молча
                    // даёт пустого человека; flushNow потом затирал исходник.
                    // Битое значение уходит в unparsed и возвращается как есть.
                    if (!v.isObject()) {
                        throw new IllegalArgumentException("запись не объект");
                    }
                    requireTextualOrMissing(v, "name");
                    requireTextualOrMissing(v, "gender");
                    requireTextualOrMissing(v, "coldReason");
                    JsonNode notesNode = v.path("notes");
                    if (!notesNode.isMissingNode() && !notesNode.isArray()) {
                        throw new IllegalArgumentException("notes не массив");
                    }
                    Person p = new Person();
                    p.userId = id;
                    p.name = v.path("name").asText("");
                    p.intimacy = v.path("intimacy").asInt(0);
                    p.coldUntil = v.path("coldUntil").asLong(0);
                    p.coldReason = v.path("coldReason").asText("");
                    p.coldAt = v.path("coldAt").asLong(0);
                    p.lastInteraction = v.path("lastInteraction").asLong(0);
                    // файл правят руками и приносят со старой машины: там
                    // встречается "female"/"женский", а контекст и разметка
                    // сообщений понимают только "f"/"m"/"" — иначе женский
                    // род молча печатался бы как мужской
                    p.gender = normalizeGender(v.path("gender").asText(""));
                    for (JsonNode n : notesNode) {
                        p.notes.add(n.asText());
                    }
                    // правленный руками/старый файл мог нести сотни заметок:
                    // контекст раздувался бы без предела
                    while (p.notes.size() > MAX_NOTES) {
                        p.notes.remove(0);
                    }
                    people.put(id, p);
                } catch (RuntimeException e) {
                    // битая запись не должна исчезать из социальной памяти молча:
                    // держим её сырой и вернём в файл при следующей записи
                    unparsed.put(entry.getKey(), entry.getValue());
                    log.warn("Пропускаю битую запись отношений {}: {}", entry.getKey(), e.getMessage());
                }
            });
            log.info("Загружено отношений: {}", people.size());
        } catch (IOException e) {
            // Не просто предупредили: файл существует, но не читается —
            // запись пустого people уничтожила бы его содержимое навсегда.
            loadFailed = true;
            log.warn("Не удалось прочитать {}: {}", file, e.getMessage());
        }
    }

    private static void requireTextualOrMissing(JsonNode value, String field) {
        JsonNode node = value.path(field);
        if (!node.isMissingNode() && !node.isTextual()) {
            throw new IllegalArgumentException("поле " + field + " не строка");
        }
    }

    /** Отложенная запись: входящее сообщение каждого человека больше не
     *  переписывает весь файл целиком — накопленные изменения пишутся разом. */
    private volatile boolean persistScheduled;

    private synchronized void persist() {
        if (persistScheduled) {
            return;
        }
        persistScheduled = true;
        try {
            Thread.ofVirtual().name("raine-relations-persist").start(() -> {
                try {
                    Thread.sleep(java.time.Duration.ofSeconds(10));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                // сброс флага и запись — под одним монитором: иначе между «флаг
                // снят» и захватом лока в flushNow поток с новой заметкой видел бы
                // несостоявшееся планирование, засыпал бы на следующие 10 с, и её
                // изменения оставались бы только в памяти до следующей записи
                synchronized (this) {
                    persistScheduled = false;
                    flushNow();
                }
            });
        } catch (RuntimeException | Error cannotStart) {
            // поток не поднялся (нехватка памяти, отказ планировщика): флаг
            // обязан сброситься, иначе ни одна заметка не попадёт на диск
            // до перезапуска — «отложено» навсегда
            persistScheduled = false;
            log.warn("Отложенная запись отношений не запланировалась: {}", cannotStart.getMessage());
        }
    }

    /** Пишет файл немедленно: при остановке debounce-поток — daemon и умирает
     *  вместе с процессом, теряя последние 10 секунд заметок обид. */
    public synchronized void flushNow() {
        if (loadFailed) {
            log.debug("Файл отношений не прочитан — перезапись пропущена, чтобы не потерять данные");
            return;
        }
        try {
            if (file.getParent() != null) {
                // Не создаём каталог заново: если его удалили (тест завершился,
                // data/ вычистили), это не повод воскрешать файл из фонового
                // потока через 10 секунд после закрытия.
                if (!Files.exists(file.getParent())) {
                    log.debug("Каталог отношений исчез — запись пропущена");
                    return;
                }
            }
            ObjectNode root = MAPPER.createObjectNode();
            for (Person p : people.values()) {
                ObjectNode v = root.putObject(String.valueOf(p.userId));
                v.put("name", p.name);
                v.put("intimacy", p.intimacy);
                v.put("coldUntil", p.coldUntil);
                v.put("coldReason", p.coldReason);
                v.put("coldAt", p.coldAt);
                v.put("lastInteraction", p.lastInteraction);
                v.put("gender", p.gender);
                var arr = v.putArray("notes");
                p.notes.forEach(arr::add);
            }
            // Нераспознанные записи возвращаем как есть, если человека ещё не
            // трогали: иначе одно битое поле стирало бы всю его историю.
            unparsed.forEach((key, raw) -> {
                long id;
                try {
                    id = Long.parseLong(key);
                } catch (NumberFormatException notAnId) {
                    id = Long.MIN_VALUE;
                }
                if (id == Long.MIN_VALUE || !people.containsKey(id)) {
                    root.set(key, raw);
                }
            });
            ru.rainedev.raine.storage.AtomicFiles.writeString(file,
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        } catch (IOException e) {
            log.warn("Не удалось сохранить отношения: {}", e.getMessage());
        }
    }
}
