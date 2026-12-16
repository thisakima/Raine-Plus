package ru.rainedev.raine.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.memory.ReplyReminder;
import ru.rainedev.raine.memory.WorkingMemory;

/**
 * Жизненный цикл: она живёт свой день, а не реагирует на уведомления.
 * Каждая итерация — момент, когда она решает, что делать:
 * полистать браузер, зайти в Telegram, написать в дневник,
 * запостить сторис, поспать, почитать чаты, ничего не делать.
 * <p>
 * Уведомления из Telegram — просто контекст, а не драйвер.
 * Модель ВСЕГДА имеет все инструменты и САМА выбирает действие.
 */
public final class LifeLoop {

    private static final Logger log = LoggerFactory.getLogger(LifeLoop.class);

    /**
     * Лимита шагов за один "момент жизни" нет и не будет: она может
     * сколько угодно работать браузером и инструментами, момент закончится
     * только её решением (wait/pause), переполнением контекста или остановкой.
     * Страховка от зацикливания — предел контекста, а не счётчик шагов.
     */
    private static final int MAX_STEPS_PER_MOMENT = Integer.MAX_VALUE;
    private static final int MAX_UNUSABLE_REPLIES = 3;
    private static final int MAX_PRIVATE_REPLIES_IN_A_ROW = 3;

    /** Предел живого контекста момента: внутренняя предохранительная
     *  константа (прежний дефолт конфига 40000), а не поведенческая настройка. */
    public static final int CONTEXT_TOKEN_LIMIT = 40_000;

    /** После какого объёма «живого» разговора сокращать старые результаты инструментов. */
    private static final long COMPRESS_AFTER_TOKENS = 10_000;

    /** Даже «пора прямо сейчас» не превращается в цикл без паузы. */
    private static final long MIN_IDLE_MILLIS = 1_000;

    private volatile boolean stopping;
    private final java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
    private volatile Thread lifeThread;
    private volatile List<Message> currentContext = new ArrayList<>();
    private volatile String latestContext = "";
    private volatile String phase = "initializing";
    private final java.util.concurrent.atomic.AtomicLong lastSentAt = new java.util.concurrent.atomic.AtomicLong();

    public String currentPhase() { return phase; }
    public long lastSentAt() { return lastSentAt.get(); }
    public void messageConfirmed(long timestamp) { lastSentAt.accumulateAndGet(timestamp, Math::max); }

    /** Совместимость: лимита шагов больше нет — момент заканчивает только она сама. */
    public void maxStepsPerMoment(int limit) {
        // намеренно пусто: предел задаёт только переполнение контекста
    }

    /**
     * Копилка «живых» сообщений момента (уведомления + ответы + результаты
     * инструментов) без неизменного префикса. Когда набирается достаточно,
     * разговор уходит в дневник — иначе долгая жизнь без перезапуска теряла бы
     * память до самого выключения.
     */
    private final List<Message> memoryAccumulator = new ArrayList<>();
    private static final int MEMORY_FLUSH_MESSAGES = 60;
    private int lastHeaderSize = 0;
    private final RecentActivity recentActivity;

    /** Параметры запуска: поток стартует только по явному start(), когда всё уже подключено. */
    private final LlmClient llm;
    private final java.util.function.Supplier<String> systemPrompt;
    /** Совместимость: конструкторы ниже принимают предел для тестов;
     *  прод всегда передаёт {@link #CONTEXT_TOKEN_LIMIT}. */
    private final int contextTokenLimit;

    /** Ссылки на компоненты для контекста. */
    private final WorkingMemory workingMemory;
    private final Mood mood;
    private final EmotionalResidue residue;
    private final Surroundings around;

    /**
     * Внутренняя погода (каприз, скука, стыд, тревога). Не final: подключается
     * после конструктора, как и остальные необязательные состояния, — тесты и
     * CLI-пробы собирают цикл без неё.
     */
    private Disposition disposition;

    /** Очередь входящих уведомлений — просто копятся как контекст. */
    // ограничена 200: submit() при переполнении сохраняет через onNotificationFailed
    private final LinkedBlockingDeque<Notification> incoming = new LinkedBlockingDeque<>(200);

    /** Генерация транспорта (меняется при переподключении). */
    private volatile long transportGeneration = 0;

    /** Коллбэки для интеграции. */
    private java.util.function.BooleanSupplier transportAvailable = () -> true;
    private boolean offlineLife = true;
    private java.util.function.LongSupplier transportGen = () -> 0L;
    private java.util.function.LongConsumer bindGen = ignored -> {};
    private java.util.function.Supplier<String> deliveryFacts = () -> "";
    private Runnable onReconnect = () -> {};
    private java.util.function.Consumer<Notification> onNotificationHandled = n -> {};
    private java.util.function.BiPredicate<Notification, RuntimeException> onNotificationFailed = (n, e) -> false;
    private Runnable onMomentEnded = () -> {};
    private NotificationRecovery recovery;
    private java.util.function.Predicate<ReplyReminder> currentReminder = reminder -> true;
    private Duration retryPause = Duration.ofSeconds(10);

    static final class UnseenNotification extends RuntimeException {
        private static final long serialVersionUID = 1L;
        UnseenNotification(String message) { super(message); }
    }

    public void currentReminder(java.util.function.Predicate<ReplyReminder> predicate) {
        currentReminder = predicate;
    }

    void retryPause(Duration pause) { retryPause = pause; }

    /** Обработчик сообщает, какие уведомления будут показаны повторно. */
    public void recoverNotifications(NotificationRecovery recovery) {
        this.recovery = recovery;
        onNotificationFailed = recovery::failed;
    }

    private Runnable onContextOverflow = () -> {};

    /** Поставщик ВСЕХ инструментов для текущего момента. */
    private java.util.function.Supplier<Toolbox> toolProvider = () -> new Toolbox();

    /** Личный дневник: недавние страницы как материал для настроения и мыслей. */
    private java.util.function.Supplier<String> journalContext = () -> "";
    private java.util.function.Supplier<String> outfitContext = () -> "";

    /**
     * Факты об аккаунте, которые меняются не по её воле: подписка Premium
     * кончилась ночью — и она должна узнать об этом из контекста, а не
     * догадываться в ответ на прямой вопрос. Раньше этих данных не было
     * вовсе: спросили «премиум ещё есть?» — и она ответила наугад.
     */
    private java.util.function.Supplier<String> accountContext = () -> "";

    /**
     * Что у неё открыто в браузере. Человек за ноутбуком знает, какая вкладка
     * перед глазами; без этого она отвечает «не помню» или выдумывает.
     * Поставщик обязан быть дешёвым: его зовут на каждый момент.
     */
    private java.util.function.Supplier<String> browserContext = () -> "";

    /**
     * Напоминания, которым пора всплыть: обещания вернуться в чат, отложенные
     * ответы. Решает она сама — код только спрашивает, что уже созрело.
     */
    private java.util.function.Supplier<List<Notification>> reminders = List::of;
    private java.util.function.LongSupplier nextReminderMillis = () -> Long.MAX_VALUE;

    /**
     * Отдых между моментами: блокируется, пока она спит или отошла.
     * Зовётся в начале каждого момента — как maybeRest() в старом цикле.
     */
    private Runnable restTick = () -> {};
    private java.util.function.BooleanSupplier resting = () -> false;

    /** Панель уходит спать на отдельном потоке. На время сна приостанавливаем и решения. */
    public void restState(java.util.function.BooleanSupplier resting) {
        this.resting = resting;
    }

    /** Как разбудить её, если она спит (Rest.wakeUp), не запуская новый отдых. */
    private Runnable wakeHook = () -> {};
    /** Просьба разбудить: панель/звонок должны прерывать не только сон,
     *  но и многочасовой #wait — иначе кнопка «разбудить» врёт. */
    private volatile boolean wakeRequested;
    /** Сколько моментов подряд провайдер отверг контекст целиком. */
    private int consecutiveOverflows;

    public LifeLoop(LlmClient llm,
                    java.util.function.Supplier<String> systemPrompt,
                    int contextTokenLimit,
                    WorkingMemory workingMemory,
                    Mood mood,
                    EmotionalResidue residue,
                    Surroundings around,
                    java.util.function.Supplier<Toolbox> toolProvider) {
        // без хранилища: факты дня живут в памяти процесса (тесты, CLI-пробы)
        this(llm, systemPrompt, contextTokenLimit, workingMemory, mood, residue,
                around, toolProvider, null);
    }

    /** Полный конструктор: со хранилищем факты дня переживают перезапуск —
     *  она помнит весь день, а не с последнего старта. */
    public LifeLoop(LlmClient llm,
                    java.util.function.Supplier<String> systemPrompt,
                    int contextTokenLimit,
                    WorkingMemory workingMemory,
                    Mood mood,
                    EmotionalResidue residue,
                    Surroundings around,
                    java.util.function.Supplier<Toolbox> toolProvider,
                    java.nio.file.Path recentActivityStore) {
        this.workingMemory = workingMemory;
        this.mood = mood;
        this.residue = residue;
        this.around = around;
        this.toolProvider = toolProvider;
        this.llm = llm;
        this.systemPrompt = systemPrompt;
        this.contextTokenLimit = contextTokenLimit;
        this.recentActivity = new RecentActivity(recentActivityStore);
    }

    /** След дня — для InnerLife: материал её собственных порывов. */
    public RecentActivity recentActivity() {
        return recentActivity;
    }

    /**
     * Запускает жизненный цикл. Зовётся ПОСЛЕ того, как все коллбэки
     * (transport, rest, journal, onMomentEnded) уже подключены —
     * иначе первый момент успел бы пройти на пустых настройках.
     */
    public synchronized void start() {
        if (lifeThread != null || stopping) {
            return;
        }
        lifeThread = Thread.ofVirtual().name("raine-life")
                .start(() -> runLife(llm, systemPrompt, contextTokenLimit));
    }

    /** Основной цикл жизни. */
    public void runLife(LlmClient llm, java.util.function.Supplier<String> systemPrompt, int contextTokenLimit) {
        // запоминаем поток, в котором реально крутится цикл: stop() должен уметь
        // его прервать, даже если цикл запустили не через start(), а напрямую
        // (так делает отладочная команда model-browser-test)
        lifeThread = Thread.currentThread();
        List<Notification> interruptedNotifications = new ArrayList<>();
        try {
            runMoments(llm, systemPrompt, contextTokenLimit, interruptedNotifications);
        } finally {
            finishNotifications(interruptedNotifications);
        }
    }

    private void finishNotifications(List<Notification> pending) {
        synchronized (incoming) {
            stopping = true;
            incoming.drainTo(pending);
        }
        try {
            failNotifications(pending, new RuntimeException("Stopping"));
        } finally {
            phase = "stopped";
            stopped.countDown();
        }
    }

    private void runMoments(LlmClient llm, java.util.function.Supplier<String> systemPrompt, int contextTokenLimit,
                            List<Notification> interruptedNotifications) {
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            // уведомления этого момента вынесены наружу: если момент сорвётся,
            // их нужно передать в onNotificationFailed, чтобы не потерять молча
            List<Notification> snapshotNotifications = new ArrayList<>();
            // снимок момента вынесен наружу: обработчикам сбоя ниже нужен
            // последний собранный контекст, чтобы не терять сделанное
            List<Message> momentSnapshot = List.of();
            // новый момент — новая пачка: порыв прошлого момента не наследуется
            impulseMoment = false;
            momentHadChatMessage = false;
            try {
                // Отдых/сон перед моментом — если пришло время спать, поток ждёт здесь
                try {
                    restTick.run();
                } catch (RuntimeException e) {
                    log.debug("Ошибка в restTick: {}", e.getMessage());
                }
                if (stopping) {
                    // Уведомления, возвращённые после смены транспорта, не
                    // должны молча исчезнуть вместе с остановкой: следующего
                    // момента уже не будет.
                    failNotifications(interruptedNotifications, new RuntimeException("Stopping"));
                    interruptedNotifications.clear();
                    return;
                }
                while (!stopping && resting.getAsBoolean()) {
                    phase = "resting";
                    Thread.sleep(Duration.ofMillis(200));
                }
                if (stopping) return;
                // Просьба разбудить уже исполнена: этот момент и есть пробуждение.
                wakeRequested = false;

                boolean transportUp = transportAvailable.getAsBoolean();
                // без сети момент не пропускается: она живёт свой день,
                // Telegram-инструментов просто нет в наборе (offlineLife всегда true)
                long generation = transportGen.getAsLong();
                if (transportUp && generation != transportGeneration) {
                    log.debug("Transport generation changed");
                    // как в NotificationLoop: реакция на переподключение только
                    // когда связь действительно есть, иначе catchUp упадёт впустую
                    onReconnect.run();
                    if (!canContinue(true, generation)) continue;
                    transportGeneration = generation;
                }
                bindGen.accept(generation);
                if (recovery != null) recovery.replay();

                // Сначала поднимаем свежие входящие: ответ собеседника мог отменить напоминание.
                if (transportUp) {
                    try {
                        for (Notification reminder : reminders.get()) {
                            // не add: на полной очереди он бросает исключение, а
                            // reminded=true уже сохранён — напоминание пропало бы.
                            // submit() на переполнении отдаёт в обработчик сбоя
                            if (reminder != null) submit(reminder);
                        }
                    } catch (RuntimeException e) {
                        log.debug("Напоминания не поднялись: {}", e.getMessage());
                    }
                }

                // Внутренняя жизнь не зависит от Telegram: порывы и отложенные
                // вкладки — это её голова, а не мессенджер. Без этого offline_life
                // обещал «живёт свой день», а мысль останавливалась вместе с сетью.
                try {
                    for (Notification inner : innerLife.get()) {
                        if (inner != null) submit(inner);
                    }
                } catch (RuntimeException e) {
                    log.debug("Внутренние порывы не поднялись: {}", e.getMessage());
                }

                // собираем контекст для этого момента
                String system = systemPrompt.get();
                Toolbox tools = toolProvider.get();
                List<Message> snapshot = buildContext(transportUp, contextTokenLimit);
                momentSnapshot = snapshot;
                setCurrentContext(snapshot);

                // finishing tools: модель сама решает, что закончила момент
                // и сколько ждать до следующего — код не назначает паузу за неё
                long[] waitSeconds = {-1};
                tools.add(Tool.named("wait")
                        .describedAs("End the current moment. Use it after an exchange settles or when you have "
                                + "nothing to add. An incoming message can bring you back earlier.")
                        .optionalInteger("minutes", "How long to wait before your next moment, in minutes")
                        .build(arguments -> {
                            waitSeconds[0] = waitDurationSeconds(arguments);
                            return "Resting.";
                        }));
                tools.add(Tool.named("pause")
                        .describedAs("Pause activity for now, same as #wait.")
                        .optionalInteger("minutes", "How long to pause, in minutes")
                        .build(arguments -> {
                            waitSeconds[0] = waitDurationSeconds(arguments);
                            return "Paused.";
                        }));

                // модель живёт момент
                boolean momentDone = false;
                // «был ли реальный разговор»: пришли уведомления или она
                // что-то сделала инструментами. Простое размышление в тишине
                // в дневник не копим — иначе память забьётся болтовнёй с собой.
                boolean hadActivity = false;
                boolean usedTools = false;
                boolean momentInterrupted = false;
                int step = 0;
                int unusableReplies = 0;
                int privateReplies = 0;
                int rejectedDrafts = 0;
                int seenNotifications = 0;
                try {
                for (; step < MAX_STEPS_PER_MOMENT && !momentDone; step++) {
                    if (stopping) break;
                    momentInterrupted = !canContinue(transportUp, generation);
                    if (momentInterrupted) break;
                    if (estimatedTokens(snapshot.subList(
                            Math.min(lastHeaderSize, snapshot.size()), snapshot.size())) >= contextTokenLimit) break;

                    if (appendNotifications(snapshot, snapshotNotifications, tools, interruptedNotifications, transportUp)) {
                        hadActivity = true;
                        privateReplies = 0;
                        rejectedDrafts = 0;
                        setCurrentContext(snapshot);
                    }

                    phase = "thinking";
                    var toolSchema = tools.asJson();
                    // #rest блокирует ход на часы: контекст, собранный до сна,
                    // иначе показывал бы модели вчерашнее «сейчас» (и она
                    // решала бы утро по вечернему времени)
                    refreshCurrentTime(snapshot);
                    // Один и тот же бюджет модели для браузера, Telegram и остальных действий.
                    if (stopping || (momentInterrupted = !canContinue(transportUp, generation))) break;
                    ChatResponse response = llm.chat(system, snapshot, toolSchema);
                    consecutiveOverflows = 0;
                    momentInterrupted = !canContinue(transportUp, generation);
                    if (stopping || momentInterrupted) break;
                    List<ToolCall> calls = response.toolCalls();
                    String text = response.text();
                    boolean truncated = response.truncated();
                    // отказ засчитываем только когда в ответе нет действий:
                    // она могла процитировать бан модерации или чужое
                    // сообщение с этими словами — и её действия валидны
                    if (response.filtered() || (calls.isEmpty() && refusal(text))) {
                        // Провайдер отказался отвечать на содержимое. Это не
                        // «мысль»: в контекст её класть нельзя — она отравит
                        // следующие шаги, а повтор в том же моменте упрётся
                        // в тот же отказ. Заканчиваем момент, следующий
                        // начнётся с чистого контекста.
                        log.info("Провайдер отказался отвечать на этот контекст — пропускаю момент");
                        // Провайдер не обработал показанные уведомления, но
                        // это не повод терять их: сохраняем в pending, как
                        // при любом сбое, иначе сообщения человека исчезают.
                        failNotifications(snapshotNotifications,
                                new RuntimeException("Provider refused this context"));
                        snapshotNotifications.clear();
                        seenNotifications = 0;
                        momentDone = true;
                        break;
                    }
                    if (truncated || (calls.isEmpty() && text.isBlank())) {
                        if (++unusableReplies >= MAX_UNUSABLE_REPLIES) {
                            // Некорректный ответ шлюза не означает, что входящее обработано.
                            // Повтор пройдёт после паузы, с одной копией уведомления на диске.
                            throw new LlmFailure(502, "Модель несколько раз вернула пустой или обрезанный ответ");
                        }
                        snapshot.add(Message.user(truncated
                                ? "Your previous response was cut off and no actions from it ran. "
                                        + "Choose one next step with complete arguments."
                                : "Your last response was empty. Choose an available action, or end the moment with #wait."));
                        setCurrentContext(snapshot);
                        continue;
                    }
                    unusableReplies = 0;
                    if (!text.isBlank()) {
                        log.info("Мысли: {}", text.strip());
                        latestContext = text.strip();
                    }
                    if (!calls.isEmpty()) {
                        log.info("Действия: {}", calls.stream().map(ToolCall::name).toList());
                    }

                    seenNotifications = snapshotNotifications.size();
                    if (calls.isEmpty()) {
                        snapshot.add(Message.assistant(text));
                        privateReplies++;
                        if (privateReplies == 1) {
                            snapshot.add(Message.user("That stayed in your thoughts. "
                                    + "Use the relevant tool if you want to act or reply. Use #wait when you have nothing to add."));
                        }
                        setCurrentContext(snapshot);
                        if (privateReplies >= MAX_PRIVATE_REPLIES_IN_A_ROW) {
                            // Без действия разговор не сдвинулся. Входящее событие разбудит цикл раньше.
                            waitSeconds[0] = 60;
                            break;
                        }
                        continue;
                    }
                    privateReplies = 0;

                    List<Message> results;
                    try {
                        phase = "acting";
                        results = tools.invoke(calls, appeared -> tools.add(appeared),
                                () -> !stopping && canContinue(transportUp, generation),
                                () -> waitSeconds[0] >= 0);
                    } catch (Toolbox.PartialFailure e) {
                        snapshot.add(response.firstMessage().orElseThrow());
                        snapshot.addAll(e.results());
                        trimContext(snapshot);
                        usedTools |= anyActionHappened(calls, e.results());
                        hadActivity |= usedTools;
                        snapshot.add(Message.user("Check the results above. Do not repeat confirmed actions. " + e.getMessage()));
                        setCurrentContext(snapshot);
                        if (++rejectedDrafts >= LowQualityException.MAX_CONSECUTIVE) {
                            waitSeconds[0] = 60;
                            break;
                        }
                        continue;
                    } catch (LowQualityException e) {
                        log.info("Черновик отклонён: {}", e.getMessage());
                        snapshot.add(response.firstMessage().orElseThrow());
                        // отказ первого вызова в шаге: остальные не исполнялись,
                        // но у каждого должен быть свой результат — иначе шлюз
                        // видит tool_calls без ответов и отвергает следующий
                        // запрос с 400 (в ветке PartialFailure выше то же самое)
                        for (int i = 0; i < calls.size(); i++) {
                            snapshot.add(i == 0
                                    ? Message.toolResult(calls.get(i).id(),
                                    "Not sent: " + e.getMessage()
                                            + " If the message still matters, fix the stated issue. "
                                            + "You can leave it here with #wait.")
                                    : Message.toolResult(calls.get(i).id(),
                                    "Not executed: the first action in this step was rejected. "
                                            + "Decide again."));
                        }
                        trimContext(snapshot);
                        setCurrentContext(snapshot);
                        if (++rejectedDrafts >= LowQualityException.MAX_CONSECUTIVE) {
                            waitSeconds[0] = 60;
                            break;
                        }
                        continue;
                    }

                    // После успешного шага у новой реплики будет свой бюджет попыток.
                    rejectedDrafts = 0;
                    snapshot.add(response.firstMessage().orElseThrow());
                    snapshot.addAll(results);
                    trimContext(snapshot);
                    usedTools |= anyActionHappened(calls, results);
                    hadActivity |= usedTools;
                    setCurrentContext(snapshot);

                    // проверяем: закончила ли она момент (wait/pause)
                    momentDone = waitSeconds[0] >= 0;
                }
                } finally {
                    if (usedTools) {
                        recentActivity.add(liveTail(snapshot));
                        // активность стоит сил, как у человека: час залипания
                        // в ленте или длинная возня с сайтом — и устала
                        try {
                            onActivityDone.accept("ты поторчала в экране немаленький кусок времени");
                        } catch (RuntimeException ignored) {
                        }
                    }
                    // Момент закончился: занятость вытесняет скуку и упрямство,
                    // а пустой момент (ничего не делала) их, наоборот, копит.
                    // Это не награда и не наказание, а то же, что бывает с
                    // человеком: безделье раздражает, дело успокаивает.
                    try {
                        if (disposition != null) {
                            if (hadActivity) {
                                disposition.busy();
                            } else {
                                disposition.idle();
                            }
                        }
                    } catch (RuntimeException ignored) {
                    }
                    try {
                        onMomentEnded.run();
                    } catch (RuntimeException e) {
                        log.warn("Не удалось завершить работу инструментов текущего момента", e);
                    }
                }

                momentInterrupted |= !canContinue(transportUp, generation);
                // остановка проверяется первой: при одновременной смене
                // транспорта уведомления уходили в interruptedNotifications,
                // а цикл тут же завершался — ни обработаны, ни сохранены
                if (stopping) {
                    // Возвращённые после смены транспорта уведомления тоже не
                    // теряем молча: следующего момента уже не будет.
                    List<Notification> lost = new ArrayList<>(interruptedNotifications);
                    lost.addAll(snapshotNotifications);
                    interruptedNotifications.clear();
                    failNotifications(lost, new RuntimeException("Stopping"));
                } else if (momentInterrupted) {
                    // Вернём только уведомления: старые вызовы инструментов не повторяем.
                    interruptedNotifications.addAll(snapshotNotifications);
                } else {
                    for (int i = 0; i < seenNotifications; i++) {
                        onNotificationHandled.accept(snapshotNotifications.get(i));
                    }
                    failNotifications(snapshotNotifications.subList(seenNotifications, snapshotNotifications.size()),
                            new UnseenNotification("Moment ended before the model responded to these notifications"));
                }
                snapshotNotifications.clear();

                // копим «живой» хвост момента (уведомления + ответы + результаты
                // инструментов, без системного промпта) в долгую память. При
                // достаточном объёме сбрасываем в дневник — иначе долгая жизнь
                // без перезапуска теряла бы память до самого выключения.
                // Пустые «подумала про себя» моменты не копим.
                List<Message> tail = liveTail(snapshot);
                long liveTokens = estimatedTokens(tail);
                boolean contextLimitReached = liveTokens >= contextTokenLimit;
                if (contextLimitReached) {
                    log.info("Разговор момента дорос до {} токенов (предел {})", liveTokens, contextTokenLimit);
                }
                boolean flush = false;
                synchronized (memoryAccumulator) {
                    if (hadActivity && !tail.isEmpty()) {
                        // в памяти текст: снимки экрана пересказу не нужны, а места занимают много
                        for (Message message : tail) {
                            memoryAccumulator.add(message.withoutAttachments());
                        }
                        flush = memoryAccumulator.size() >= MEMORY_FLUSH_MESSAGES
                                || estimatedTokens(memoryAccumulator) >= contextTokenLimit;
                    }
                    // хвост момента уже в копилке (или его не было): держать его
                    // ещё и в currentContext нельзя — иначе попадёт в память дважды
                    currentContext = new ArrayList<>();
                }
                // хвост уже перенесён: saveCrashedTail на остановке/исключении
                // не должен добавлять его в копилку второй раз (последний момент
                // уезжал в дневник дважды)
                momentSnapshot = List.of();
                // Нить момента не умирает с контекстом: если она была посреди
                // чего-то (переполнение, а не её wait), следующий момент узнаёт,
                // чем она была занята, — как человек помнит, что делал минуту назад.
                if (contextLimitReached && hadActivity && !stopping) {
                    continuationNote = "You were in the middle of something just before this "
                            + "(the moment grew too long and was rolled over). What you were doing, "
                            + "from your own recent actions:\n" + summarizeTail(tail)
                            + "\nThe screen/tab is likely still as you left it. Decide whether to "
                            + "pick up where you left off or start something new.";
                } else if (waitSeconds[0] >= 0) {
                    continuationNote = "";
                }
                if (flush && !stopping) {
                    // rememberConversation берёт loop.takeContext() (= накопленное)
                    // и сам очищает контекст после сохранения
                    onContextOverflow.run();
                }

                // Активный момент, упёршийся в лимит, продолжается с новым контекстом.
                // Для явного ожидания используем выбранную длительность.
                if (stopping) break;
                phase = "waiting";
                long idleSec;
                if (momentInterrupted) {
                    continue;
                } else if (waitSeconds[0] >= 0) {
                    idleSec = Math.max(60, waitSeconds[0]);
                } else if (usedTools && (step >= MAX_STEPS_PER_MOMENT || contextLimitReached)) {
                    idleSec = 1;
                } else {
                    // Пауза после момента — не жребий 30-300 с: человек
                    // либо уходит (wait с минутами), либо остаётся рядом
                    // и подхватывает следующее сообщение почти сразу.
                    // Случайный idle до 5 минут между репликами в одном
                    // разговоре — самый машинный ритм из всех.
                    idleSec = 5;
                }
                // Локальные события будят и без Telegram. Даже при просроченном
                // напоминании оставляем паузу, чтобы не зациклить запросы к модели.
                long idleMillis = Math.clamp(nextReminderMillis.getAsLong(), MIN_IDLE_MILLIS, idleSec * 1000);
                waitForNextMoment(idleMillis, transportUp, generation);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // остановка не должна терять неразобранные входящие: отдаём их
                // в обработчик сбоя — как при обычной ошибке момента. Сюда же
                // попадают уведомления, возвращённые после смены транспорта.
                List<Notification> lost = new ArrayList<>(interruptedNotifications);
                lost.addAll(snapshotNotifications);
                interruptedNotifications.clear();
                failNotifications(lost, new RuntimeException("Interrupted", e));
                snapshotNotifications.clear();
                saveCrashedTail(momentSnapshot);
                return;
            } catch (RuntimeException e) {
                if (!stopping && !Thread.currentThread().isInterrupted()) {
                    phase = "error";
                    log.error("Ошибка в жизненном цикле", e);
                }
                // Ошибка этого запроса относится только к показанным уведомлениям.
                // Например, отказ в автономном режиме не должен заблокировать
                // отложенное превью из Telegram до следующего запуска.
                saveUnseen(interruptedNotifications);
                boolean replaying = failNotifications(snapshotNotifications, e);
                // Если модель даже не ответила, повторно показанные уведомления
                // попадут в память на успешном шаге. Ответы и результаты действий
                // всегда сохраняем, даже если сеть оборвалась на следующем шаге.
                if (replaying && liveTail(momentSnapshot).stream().allMatch(m -> m.role() == Message.Role.USER)) {
                    momentSnapshot = List.of();
                    setCurrentContext(momentSnapshot);
                }
                if (stopping || Thread.currentThread().isInterrupted()) {
                    // Контекст заберёт поток завершения. Прерванный поток
                    // не должен снимать его перед записью через FileChannel.
                    saveCrashedTail(momentSnapshot);
                    return;
                }
                // Переполнение контекста повтором не лечится: без сброса следующий
                // момент повторяет тот же запрос и падает снова — цикл без памяти.
                // Обёртка обязательна: обработчик сохранения пишет на диск и ходит
                // в сеть, и его исключение уронило бы цикл жизни навсегда — процесс
                // жив, Telegram подключён, а она больше не думает.
                try {
                    if (e instanceof LlmFailure failure && failure.contextOverflow()) {
                        consecutiveOverflows++;
                        log.warn("Запрос не влез в контекст модели — сбрасываю разговор в дневник");
                        saveCrashedTail(momentSnapshot);
                        onContextOverflow.run();
                        if (consecutiveOverflows >= 3) {
                            log.error("Контекст переполняется {} моментов подряд: даже пустой хвост "
                                    + "не проходит. Проверьте рабочий контекст/промпт и лимит модели.", consecutiveOverflows);
                        }
                    } else {
                        consecutiveOverflows = 0;
                        if (saveCrashedTail(momentSnapshot)) {
                            onContextOverflow.run();
                        }
                    }
                } catch (RuntimeException saveFailure) {
                    log.error("Сохранение при сбое момента не удалось — цикл продолжает жить", saveFailure);
                }
                if (stopping) return;
                // 401/402 (ключ/баланс) и повторяющееся переполнение контекста
                // повтором каждые 10 секунд не лечатся — это только шторм
                // запросов и логов. Ждём дольше, оператор успевает увидеть.
                Duration pause = Duration.ofMinutes(5);
                if (!(e instanceof LlmFailure failure && failure.requiresOperator())
                        && consecutiveOverflows < 3) {
                    pause = retryPause;
                }
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            } catch (StackOverflowError e) {
                // глубоко вложенный JSON/инструмент убивал поток жизни молча:
                // процесс жив, Telegram подключён, а она больше не думает.
                // После раскрутки стека продолжать безопасно; OOM не ловим —
                // продолжение после него чинит одно и ломает другое
                phase = "error";
                log.error("Переполнение стека в моменте — пережил, продолжаю", e);
                try {
                    saveCrashedTail(momentSnapshot);
                } catch (RuntimeException ignored) {
                }
                saveUnseen(interruptedNotifications);
                failNotifications(snapshotNotifications, new RuntimeException("StackOverflowError in moment", e));
                snapshotNotifications.clear();
                try {
                    Thread.sleep(Duration.ofSeconds(10));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean canContinue(boolean up, long generation) {
        return !resting.getAsBoolean() && transportAvailable.getAsBoolean() == up && (!up || transportGen.getAsLong() == generation);
    }

    private void waitForNextMoment(long idleMillis, boolean transportUp, long generation) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, idleMillis));
        while (!stopping && canContinue(transportUp, generation)) {
            // Панель/звонок просят проснуться: не ждём, пока истечёт #wait.
            if (wakeRequested) {
                wakeRequested = false;
                return;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return;
            Notification next = incoming.poll(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS);
            if (next != null) {
                // очередь ограничена: между poll и возвратом
                // другой поток мог занять освободившееся место. addFirst на
                // полной очереди бросает IllegalStateException и теряет само
                // уведомление; offerFirst отдаёт его обработчику сбоя, как
                // submit() при переполнении.
                boolean returned;
                synchronized (incoming) {
                    returned = incoming.offerFirst(next);
                }
                if (!returned) failNotifications(List.of(next), new UnseenNotification("Queue full"));
                return;
            }
        }
    }

    private static long waitDurationSeconds(com.fasterxml.jackson.databind.JsonNode arguments) {
        long minutes = !arguments.has("minutes") ? 0 : Numbers.longAt(arguments, "minutes")
                .orElseThrow(() -> new IllegalArgumentException("minutes must be a whole number"));
        // wait без минут = «минуту-другую и вернусь», а не «спрашивай меня
        // каждую секунду»: минимум защищает и счёт поставщика, и от вида
        // автоматизации, которую Telegram не прощает
        return Math.clamp(minutes, 1, 24 * 60) * 60L;
    }

    /**
     * Было ли в шаге хоть одно действие, которое действительно произошло.
     * <p>
     * Считать по одному факту вызова нельзя: вызов, отклонённый сменой
     * транспорта или концом момента, возвращает «Not executed», и она уставала
     * бы от действий, которых не было, а хвост момента записывался бы в память
     * как прожитый день.
     */
    static boolean anyActionHappened(List<ToolCall> calls, List<Message> results) {
        for (int i = 0; i < calls.size() && i < results.size(); i++) {
            if (Toolbox.FINISHING.contains(calls.get(i).name())) {
                continue;
            }
            String text = results.get(i).content();
            if (text == null) {
                // результата нет — значит инструмент отработал без текста
                return true;
            }
            if (RecentActivity.completed(calls.get(i).name(), text)) return true;
        }
        return false;
    }

    /**
     * Отказ провайдера по политике содержимого. Приходит обычным текстом с
     * кодом 200, поэтому без проверки он уходит в контекст как «мысль».
     */
    static boolean refusal(String text) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("prohibited use policy")
                || lower.contains("could not be submitted")
                || lower.contains("prompt contains sensitive words")
                || lower.contains("can't assist with that")
                || lower.contains("cannot assist with that")
                || lower.contains("violates our usage policy")
                || lower.contains("violates the usage policy")
                || lower.contains("violates our content policy")
                || lower.contains("content policy violation");
    }

    /**
     * Сокращает старые результаты инструментов: последние четыре остаются
     * целыми, всё, что раньше и длиннее — обрезается. Разговор от этого не
     * теряет нить (важно, что было только что), но перестаёт расти линейно.
     */
    static void compressOldToolResults(List<Message> snapshot) {
        final String marker = "\n…[старый результат сокращён]";
        int seen = 0;
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Message message = snapshot.get(i);
            if (message.role() != Message.Role.TOOL) {
                continue;
            }
            seen++;
            if (seen <= 4) {
                continue;
            }
            String content = message.content();
            if (content != null && content.length() > 1200 && !content.endsWith(marker)) {
                // head, а не substring: результат инструмента — чужой текст с
                // эмодзи, и срез посреди пары оставлял непарный суррогат в теле
                // запроса, на котором шлюз отвечает 400
                snapshot.set(i, message.withContent(
                        ru.rainedev.raine.phone.ControlMarkers.head(content, 1200) + marker));
            }
        }
    }

    /**
     * Держит «живой» хвост момента в границах: последние снимки экрана
     * остаются с картинкой, старые остаются только текстом, а длинные
     * результаты инструментов сокращаются.
     * <p>
     * Длинный заход в браузере копит огромные снимки страниц: каждый следующий
     * запрос тащит их все, и он растёт до сотен килобайт. Важны последние,
     * а не то, что было десять шагов назад.
     */
    private void trimContext(List<Message> snapshot) {
        evictOldScreenshots(snapshot);
        if (textTokens(liveTail(snapshot)) > COMPRESS_AFTER_TOKENS) {
            compressOldToolResults(snapshot);
        }
    }

    /** Сколько последних снимков экрана остаются в контексте с картинкой. */
    static final int KEEP_SCREENSHOTS = 4;

    static void evictOldScreenshots(List<Message> snapshot) {
        int kept = 0;
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Message message = snapshot.get(i);
            var attached = message.attachmentsOrEmpty();
            if (attached.isEmpty()) {
                continue;
            }
            int room = KEEP_SCREENSHOTS - kept;
            if (room <= 0) {
                snapshot.set(i, message.withoutAttachments());
            } else if (attached.size() <= room) {
                kept += attached.size();
            } else {
                // в одном сообщении картинок больше, чем осталось места:
                // сохраняем самые свежие, а не снимаем все — иначе альбом
                // из пяти фото оставлял модель совсем без картинок
                snapshot.set(i, message.withAttachments(
                        attached.subList(attached.size() - room, attached.size())));
                kept = KEEP_SCREENSHOTS;
            }
        }
    }

    /** Грубая цена одного снимка экрана в токенах (экран 1280×800). */
    static final long IMAGE_TOKENS = 1300;

    /** Текущее местное время строкой для контекста. */
    static String currentLocalTime() {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now();
        return now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                + " " + now.getZone().getId();
    }

    /**
     * Освежает «Current local time» на месте.
     * <p>
     * Контекст собирается один раз на момент, а #rest блокирует ход на часы.
     * Без обновления модель после пробуждения видит вчерашнее «сейчас» и
     * решает утро по вечернему времени.
     */
    static void refreshCurrentTime(List<Message> snapshot) {
        String line = "Current local time: " + currentLocalTime();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Message message = snapshot.get(i);
            if (message.role() == Message.Role.USER && message.content() != null
                    && message.content().startsWith("Current local time: ")) {
                snapshot.set(i, Message.user(line));
                return;
            }
        }
    }

    /** Грубая оценка токенов разговора без системного промпта и описаний инструментов. */
    static long estimatedTokens(List<Message> messages) {
        return textTokens(messages) + messages.stream().mapToLong(m -> m.attachmentsOrEmpty().size() * IMAGE_TOKENS).sum();
    }

    /** То же без картинок: по нему решается, пора ли сокращать старые результаты. */
    static long textTokens(List<Message> messages) {
        long chars = 0;
        for (Message message : messages) {
            if (message.content() != null) {
                chars += message.content().length();
            }
            // reasoning_content тоже отправляется шлюзу на каждом шаге.
            if (message.reasoningContent() != null) chars += message.reasoningContent().length();
            for (ToolCall call : message.toolCallsOrEmpty()) {
                if (call.name() != null) chars += call.name().length();
                if (call.arguments() != null) chars += call.arguments().length();
            }
        }
        // смешанный русский/английский текст: около трёх символов на токен
        return chars / 3;
    }

    /** Публикует хвост момента для панели и сохранения. Присвоение — под тем же
     *  монитором, под которым context()/takeContext() читают: иначе сохранение
     *  на другом потоке могло увидеть полусобранный контекст. */
    private void setCurrentContext(List<Message> snapshot) {
        synchronized (memoryAccumulator) {
            currentContext = liveTail(snapshot);
        }
    }

    /**
     * «Живой» хвост момента: всё, что идёт после неизменного заголовка
     * (системный промпт, память, настроение, окружение). Именно его сохраняют
     * в дневник — заголовок туда попадать не должен, иначе в память уедет
     * 35-тысячный системный промпт и сломает пересказ.
     */
    private List<Message> liveTail(List<Message> snapshot) {
        int from = Math.min(lastHeaderSize, snapshot.size());
        return new ArrayList<>(snapshot.subList(from, snapshot.size()));
    }

    /**
     * Хвост сорвавшегося момента — тоже её жизнь: переносим в копилку памяти
     * так же, как на нормальном конце момента, иначе крэш терял реплики и
     * результаты инструментов молча. Возвращает true, если копилка доросла
     * до сброса. Хвост уже в копилке — в currentContext его оставлять нельзя,
     * иначе в память он уйдёт дважды.
     */
    private boolean saveCrashedTail(List<Message> snapshot) {
        List<Message> tail = liveTail(snapshot);
        if (tail.isEmpty()) return false;
        synchronized (memoryAccumulator) {
            for (Message message : tail) {
                memoryAccumulator.add(message.withoutAttachments());
            }
            currentContext = new ArrayList<>();
            return memoryAccumulator.size() >= MEMORY_FLUSH_MESSAGES
                    || estimatedTokens(memoryAccumulator) >= contextTokenLimit;
        }
    }

    /** Значение поставщика контекста; null — пустая строка, а не NPE в блоке. */
    private static String text(java.util.function.Supplier<String> supplier) {
        try {
            String value = supplier.get();
            return value == null ? "" : value;
        } catch (RuntimeException e) {
            log.debug("Блок контекста не собрался: {}", e.getMessage());
            return "";
        }
    }

    /** Строит контекст для текущего момента. */
    private List<Message> buildContext(boolean transportUp, int contextTokenLimit) {
        List<Message> snapshot = new ArrayList<>();
        // Системный промпт добавит LLM-клиент; история содержит только контекст.

        // Порядок блоков выбран по изменчивости: сверху то, что меняется редко,
        // снизу — то, что меняется каждый момент. Провайдер кэширует только
        // неизменный префикс, поэтому одна изменчивая строка в начале обесценила
        // бы кэш для всего, что идёт после неё. Здесь системный промпт, память,
        // дневник и чужие фразы стоят первыми и переиспользуются, а состояние,
        // доставка и время — в самом конце.

        // working memory — меняется после сброса разговора, а не каждый момент
        if (workingMemory != null) {
            String wm = workingMemory.read();
            if (!wm.isBlank()) snapshot.add(Message.user("<working_memory>\n" + wm + "\n</working_memory>"));
        }

        // её собственные затеи: меняются редко, поэтому стоят высоко — и в
        // кэше префикса, и в её голове это «кто я и куда иду», а не «что сейчас»
        String projects = text(intentions);
        if (!projects.isBlank()) {
            snapshot.add(Message.user(projects));
        }

        // личный дневник (недавние мысли)
        String journalText = journalContext.get();
        if (journalText != null && !journalText.isBlank()) {
            snapshot.add(Message.user("<your_personal_diary>\n"
                    + "Private reflections from earlier days. Later events may have changed how you feel.\n"
                    + journalText
                    + "</your_personal_diary>\n"));
        }

        // ── дальше идут изменчивые блоки: они ломают кэш, поэтому стоят в конце ──

        // mood — меняется в течение дня
        if (mood != null) {
            String m = mood.asPromptSuffix();
            if (!m.isBlank()) snapshot.add(Message.user(m));
        }

        // внутренняя погода: каприз, скука, стыд, тревога — рядом с настроением,
        // потому что она тоже «как она себя чувствует прямо сейчас», а не факт о мире
        try {
            String inside = disposition == null ? "" : disposition.asPromptSuffix();
            if (!inside.isBlank()) snapshot.add(Message.user(inside));
        } catch (RuntimeException ignored) {
            // погода — украшение, не опора
        }

        // emotional residue стоит НЕ здесь: он решает, каким голосом она
        // ответит прямо сейчас, поэтому живёт в самом конце контекста —
        // рядом с решением, а не в середине среди служебных блоков

        // surroundings — время суток и погода
        if (around != null) {
            String a = around.asPromptSuffix();
            if (!a.isBlank()) snapshot.add(Message.user(a));
        }

        // null от поставщика (пустая настройка, сбой внутри) не должен ронять
        // построение контекста: момент обрывался бы на пустом месте
        String outfit = text(outfitContext);
        if (!outfit.isBlank()) snapshot.add(Message.user("<current_outfit>\n" + outfit + "\n</current_outfit>"));

        // состояние аккаунта: подписка кончилась — она узнаёт из контекста,
        // а не выдумывает ответ на прямой вопрос о себе
        String account = text(accountContext);
        if (!account.isBlank()) snapshot.add(Message.user("<your_account>\n" + account + "\n</your_account>"));

        // что открыто в браузере: как человек, который видит свою вкладку
        String browser = text(browserContext);
        if (!browser.isBlank()) snapshot.add(Message.user("<your_browser>\n" + browser + "\n</your_browser>"));

        // возможности прямо сейчас — в конец контекста: стикеры/голос/реакции
        // забывались в глубине промпта, в момент решения они должны быть перед глазами
        String caps = text(capabilities);
        if (!caps.isBlank()) snapshot.add(Message.user("<capabilities>\n" + caps + "\n</capabilities>"));

        // delivery facts — меняются после каждой отправки, поэтому в самом конце
        String facts = text(deliveryFacts);
        if (!facts.isBlank()) snapshot.add(Message.user(facts));

        // время — меняется каждый момент
        snapshot.add(Message.user("Current local time: " + currentLocalTime()));
        String recent = recentActivity.asPrompt(Math.max(0, contextTokenLimit / 2));
        if (!recent.isBlank()) snapshot.add(Message.user(recent));
        // вчерашние факты: «вчера я писала ему в ВК» живёт ещё день
        String yesterday = recentActivity.yesterdayFacts();
        if (!yesterday.isBlank()) snapshot.add(Message.user(yesterday));
        // след лент и вообще увиденного онлайн: материал «вернись к тому видео»
        try {
            String feed = socialFeed.get();
            if (!feed.isBlank()) snapshot.add(Message.user("<your_feed_memory>\n" + feed + "\n</your_feed_memory>"));
        } catch (RuntimeException ignored) {
            // память лент — украшение: сбой не ломает контекст
        }
        // приснившееся этой ночью: остаётся с утра и растворяется к вечеру
        try {
            String dream = dreams.get();
            if (!dream.isBlank()) snapshot.add(Message.user(dream));
        } catch (RuntimeException ignored) {
            // сон не обязан вспоминаться
        }
        // её собственный ритм: «в это время ты обычно …» — из прожитых дней
        try {
            String habit = habits.get();
            if (!habit.isBlank()) snapshot.add(Message.user(habit));
        } catch (RuntimeException ignored) {
            // привычка — украшение, не опора
        }
        // что она замечает про себя сама: «весь день в браузере», «не ответила»
        try {
            String self = selfObservation.get();
            if (!self.isBlank()) snapshot.add(Message.user(self));
        } catch (RuntimeException ignored) {
            // самосознание не обязано срабатывать
        }
        // тело: голод, сонливость, болезнь — не из часа, а из событий
        try {
            String feel = body.get();
            if (!feel.isBlank()) snapshot.add(Message.user(feel));
        } catch (RuntimeException ignored) {
            // тело — украшение, не опора
        }
        // эмоциональный след — в самом конце, перед решением: он определяет,
        // каким голосом она ответит, а не что она вообще сделает. Раньше блок
        // стоял в середине, и в ответе он не отражался: обида «сгорала» в
        // первом же сообщении. Пустая строка — всё отпустило, тогда молчим.
        try {
            String r = residue == null ? "" : residue.asPromptSuffix();
            if (!r.isBlank()) snapshot.add(Message.user(r));
        } catch (RuntimeException ignored) {
            // след — украшение, не опора
        }
        // нить предыдущего момента: при переполнении она не должна теряться
        String continuation = continuationNote;
        if (!continuation.isBlank()) {
            snapshot.add(Message.user("<just_before_this>\n" + continuation + "\n</just_before_this>"));
            continuationNote = "";   // одноразовая: прочитана — больше не тянем
        }
        snapshot.add(Message.user("Choose the next step from this moment and the conversation. "
                + "Pick up an unfinished task when there is a reason to continue. Once an exchange is complete "
                + "or you have nothing to add, use #wait or #pause. Rest when the current state calls for it."
                + (transportUp ? "" : " Native Telegram is currently unavailable.")));

        // здесь заканчивается неизменный префикс (для кэша) и служебная строка
        // времени; дальше начинается «живая» часть момента — её и копим в память.
        lastHeaderSize = snapshot.size();
        return snapshot;
    }

    /** Adds incoming notifications at the next decision, without interrupting a tool. */
    private boolean appendNotifications(List<Message> snapshot, List<Notification> drainedNotifications, Toolbox tools,
                                        List<Notification> interrupted, boolean transportUp) {
        List<Notification> combined = new ArrayList<>(interrupted);
        interrupted.clear();
        synchronized (incoming) {
            incoming.drainTo(combined);
        }
        List<Notification> pending = new ArrayList<>();
        var seenChats = new java.util.HashSet<String>();
        // Свежее уведомление из того же чата заменяет старое, включая catch-up.
        for (Notification notice : combined.reversed()) {
            String tag = chatNoticeTag(notice);
            // За время ожидания модели, переподключения или перезапуска
            // собеседник мог уже ответить. Проверяем перед добавлением в запрос.
            if (notice.reminder() != null && !currentReminder.test(notice.reminder())) {
                if (notice.pendingFile() != null) onNotificationHandled.accept(notice);
                continue;
            }
            if (tag != null && !seenChats.add(tag)) {
                if (notice.pendingFile() != null) onNotificationHandled.accept(notice);
            } else {
                (tag == null || transportUp ? pending : interrupted).add(notice);
            }
        }
        java.util.Collections.reverse(pending);
        java.util.Collections.reverse(interrupted);
        if (pending.isEmpty()) return false;

        // «Момент по своей воле»: ни одного сообщения от людей за весь момент.
        // Нужен инструментам: когда она сама решает чем заняться, список чатов
        // стоит показать без непрочитанного — иначе она снова отвечает, а не
        // возвращается к заглохшим разговорам, ради которых порыв и приходил.
        // Отметка «человек писал» живёт весь момент и не сбрасывается: иначе
        // следующая пачка из одних порывов снова объявила бы момент своим,
        // хотя человек уже написал — и чат с непрочитанным пропал бы из списка.
        if (pending.stream().anyMatch(notice -> chatNoticeTag(notice) != null)) {
            momentHadChatMessage = true;
        }
        impulseMoment = !momentHadChatMessage;

        drainedNotifications.addAll(pending);
        var bindings = attachNotificationTools(pending, tools);
        StringBuilder sb = new StringBuilder("<incoming_notifications>\n");
        sb.append("New notifications. Decide whether to keep doing what you were doing or look at one now.\n")
          .append("Use the exact tool names listed below. To open a chat, pass its chat_id to #open_chat_by_id.\n");
        for (int i = 0; i < pending.size(); i++) {
            Notification n = pending.get(i);
            if (n.text() != null && !n.text().isBlank()) sb.append("— ").append(n.text()).append('\n');
            if (!bindings.get(i).isEmpty()) {
                sb.append("  Tools for this notification: ")
                        .append(String.join(", ", bindings.get(i))).append('\n');
            }
        }
        snapshot.add(Message.user(sb.append("</incoming_notifications>\n").toString()));
        // память подмешивается по теме уведомления: в начале момента темы нет,
        // и вспоминать было бы нечего. Раньше этого не было вовсе — оставался
        // только #ask
        try {
            List<Message> topic = pending.stream()
                    .map(n -> n.text() == null ? "" : n.text())
                    .filter(text -> !text.isBlank())
                    .map(Message::user)
                    .toList();
            if (!topic.isEmpty()) {
                String recalled = memoryRecall.apply(topic);
                if (recalled != null && !recalled.isBlank()) {
                    snapshot.add(Message.user(recalled));
                }
            }
        } catch (RuntimeException ignored) {
            // без воспоминаний разговор беднее, но продолжается
        }
        return true;
    }

    // Старые сохранённые превью могли начинаться сразу после тега, без перевода строки.
    private static final java.util.regex.Pattern CHAT_NOTICE =
            java.util.regex.Pattern.compile("<notification chat_id=\"-?[0-9]+\">");

    private static String chatNoticeTag(Notification notice) {
        if (notice.ownText() || notice.text() == null) return null;
        var tag = CHAT_NOTICE.matcher(notice.text());
        return tag.lookingAt() ? tag.group() : null;
    }

    /** Bind each notification's actions independently; bare names must never point at another chat. */
    static List<List<String>> attachNotificationTools(List<Notification> pending, Toolbox tools) {
        var reserved = new java.util.HashSet<>(tools.schemaNames());
        reserved.addAll(Toolbox.FINISHING);
        var counts = new java.util.HashMap<String, Integer>();
        for (var n : pending) {
            if (n.tools() != null) {
                for (Tool tool : n.tools().all()) counts.merge(tool.name(), 1, Integer::sum);
            }
        }
        var used = new java.util.HashSet<>(reserved);
        used.addAll(counts.keySet());
        List<List<String>> bindings = new ArrayList<>();
        for (Notification n : pending) {
            List<String> names = new ArrayList<>();
            bindings.add(names);
            if (n.tools() == null) continue;
            for (Tool tool : n.tools().all()) {
                String name = tool.name();
                if (reserved.contains(name) || counts.get(name) > 1) {
                    int index = bindings.size();
                    String base = name.substring(0, Math.min(name.length(), 48));
                    String alias = base + "_notice_" + index;
                    while (!used.add(alias)) alias = base + "_notice_" + ++index;
                    tool = tool.renamed(alias);
                }
                tools.add(tool);
                names.add("#" + tool.name());
            }
        }
        return bindings;
    }

    /** Добавить входящее уведомление в очередь (не блокирует, просто копится). */
    public void submit(Notification notification) {
        if (!trySubmit(notification)) {
            failNotifications(List.of(notification), stopping ? new RuntimeException("Stopping") : new UnseenNotification("Queue full"));
        }
    }

    /** Повтор из pending при отказе оставляет исходный файл на месте. */
    public boolean trySubmit(Notification notification) {
        synchronized (incoming) {
            if (stopping) return false;
            String tag = chatNoticeTag(notification);
            if (notification.pendingFile() == null) {
                boolean accepted = incoming.offer(notification);
                if (accepted && tag != null && recovery != null) recovery.submitted(tag);
                return accepted;
            }
            // Восстановление идёт после catch-up. Старая копия не должна
            // вытеснить более свежее превью при дедупликации по чату.
            if (tag == null || ((recovery == null || !recovery.superseded(notification.pendingFile(), tag))
                    && incoming.stream().noneMatch(n -> n.pendingFile() == null && tag.equals(chatNoticeTag(n))))) {
                return incoming.offer(notification);
            }
        }
        onNotificationHandled.accept(notification);
        return true;
    }

    /** Принудительно разбудить для обработки (например, пришло сообщение). */
    public void wakeUp() {
        // Флаг, а не только wakeHook: им же прерывается многочасовой #wait,
        // в котором поток не спит, а опрашивает очередь раз в секунду.
        wakeRequested = true;
        try {
            wakeHook.run();
        } catch (RuntimeException e) {
            log.debug("Не удалось разбудить: {}", e.getMessage());
        }
    }

    /** Отдать уведомления обработчику сбоя, не теряя их из-за его собственной ошибки. */
    private void saveUnseen(List<Notification> deferred) {
        if (deferred.isEmpty()) return;
        failNotifications(deferred, new UnseenNotification("Transport changed before this notification was shown"));
        deferred.clear();
    }

    private boolean failNotifications(List<Notification> notifications, RuntimeException cause) {
        boolean retryAll = !notifications.isEmpty();
        // Обработчик пишет через FileChannel. С выставленным флагом прерывания
        // даже первая запись завершается ClosedByInterruptException.
        boolean interrupted = Thread.interrupted();
        try {
            for (Notification n : notifications) {
                try {
                    retryAll &= onNotificationFailed.test(n, cause);
                } catch (RuntimeException e) {
                    retryAll = false;
                    log.error("Не удалось сохранить уведомление", e);
                }
            }
            return retryAll;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Доступен ли транспорт (для совместимости). */
    public boolean available() {
        return transportAvailable.getAsBoolean();
    }

    /** Текущая генерация транспорта. */
    public long generation() {
        return transportGeneration;
    }

    /** Принимает ли порывы (для Spontaneity — теперь всегда true). */
    public boolean acceptsImpulses() {
        return true;
    }

    /**
     * Момент начался не с чужого сообщения, а с её собственной мысли.
     * Сбрасывается в начале каждого момента: следующая пачка уведомлений
     * решает заново.
     */
    private volatile boolean impulseMoment;

    /** Человек написал хоть раз за этот момент: «свой» он уже быть не может. */
    private volatile boolean momentHadChatMessage;

    public boolean inImpulseMoment() {
        return impulseMoment;
    }

    /** Последний контекст как текст (для панели и дневника). */
    public String latestContextText() {
        return latestContext;
    }

    /** Высокоприоритетное уведомление — кладём в начало очереди. */
    public void submitFirst(Notification notification) {
        Notification rejected;
        synchronized (incoming) {
            if (stopping) {
                rejected = notification;
            } else {
                if (incoming.offerFirst(notification)) return;
                rejected = incoming.pollLast();
                incoming.addFirst(notification);
            }
        }
        if (rejected != null) {
            failNotifications(List.of(rejected), stopping
                    ? new RuntimeException("Stopping") : new UnseenNotification("Evicted by urgent notification"));
        }
    }

    /**
     * Остановка цикла. Не блокирует: только просит цикл завершиться и будит поток.
     * Дождаться завершения — через {@link #awaitStopped(java.time.Duration)}.
     * Так вызывающий сам решает, сколько ждать (в RaineApp это SHUTDOWN_GRACE).
     */
    public synchronized void stop() {
        if (stopping) return;
        stopping = true;
        Thread thread = lifeThread;
        if (thread != null) {
            thread.interrupt();
        } else {
            // цикл ещё не запускали (сбой на старте приложения): ждать
            // awaitStopped нечего — иначе остановка висела бы весь таймаут
            finishNotifications(new ArrayList<>());
        }
    }

    /** Ожидание остановки с таймаутом. */
    public boolean awaitStopped(java.time.Duration timeout) {
        try {
            return stopped.await(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Текущий контекст (для панели и JournalWriter). */
    public List<Message> context() {
        synchronized (memoryAccumulator) {
            if (memoryAccumulator.isEmpty()) return List.copyOf(currentContext);
            List<Message> combined = new ArrayList<>(memoryAccumulator);
            combined.addAll(currentContext);
            return List.copyOf(combined);
        }
    }

    /** Снимает контекст и тут же очищает его — одной операцией, чтобы
     *  сохранение при остановке не могло потерять то, что цикл добавил
     *  между копированием и очисткой. */
    public List<Message> takeContext() {
        synchronized (memoryAccumulator) {
            List<Message> taken = new ArrayList<>(memoryAccumulator);
            taken.addAll(currentContext);
            memoryAccumulator.clear();
            currentContext = new ArrayList<>();
            return List.copyOf(taken);
        }
    }

    /** Вернуть снятый разговор, если не удалось даже записать страховочную копию. */
    public void restoreContext(List<Message> taken) {
        synchronized (memoryAccumulator) {
            memoryAccumulator.addAll(0, taken);
        }
    }

    public void clearContext() {
        // атомарно: очистка накопителя и текущего контекста — одна операция,
        // иначе между ними цикл мог докинуть сообщений, и они терялись
        synchronized (memoryAccumulator) {
            memoryAccumulator.clear();
            currentContext = new ArrayList<>();
        }
    }


    public void onContextOverflow(Runnable action) {
        this.onContextOverflow = action != null ? action : () -> {};
    }

    /** Количество непрочитанных уведомлений в очереди. */
    public int queued() {
        return incoming.size();
    }

    /** Непрочитанные уведомления как список (для панели и дневника). */
    public List<Notification> notifications() {
        return new ArrayList<>(incoming);
    }

    /** Удалить уведомления по тегу (для TelegramTools). */
    public int discardMatching(String tag) {
        if (tag == null || tag.isEmpty()) {
            return 0;
        }
        int discarded = 0;
        for (Notification notification : List.copyOf(incoming)) {
            String text = notification.text();
            if (text == null) continue;
            boolean matches = notification.ownText() ? text.equals(tag) : text.contains(tag);
            if (matches && incoming.remove(notification)) {
                if (notification.pendingFile() != null) onNotificationHandled.accept(notification);
                discarded++;
            }
        }
        return discarded;
    }

    /** Установить текущий chat_id (для TelegramTools). */
    public void setCurrentChatId(long chatId) {
        // не используется в LifeLoop
    }

    /** Коллбэк на бездействие (для совместимости). */
    public void onIdle(Runnable cb) {
        // LifeLoop сам управляет паузами между моментами
    }

    public void transport(java.util.function.BooleanSupplier available,
                          java.util.function.LongSupplier generation,
                          java.util.function.LongConsumer bind,
                          java.util.function.Supplier<String> facts,
                          Runnable onReconnect) {
        this.transportAvailable = available;
        this.transportGen = generation;
        this.bindGen = bind;
        this.deliveryFacts = facts;
        this.onReconnect = onReconnect;
    }

    /** Совместимость: жизнь без Telegram теперь безусловна — она живёт
     *  свой день и без сети, флаг больше не нужен. */
    public void offlineLife(boolean enabled) {
        this.offlineLife = true;
    }

    public void onNotificationHandled(java.util.function.Consumer<Notification> cb) {
        this.onNotificationHandled = cb;
    }

    public void onMomentEnded(Runnable cb) {
        this.onMomentEnded = cb;
    }

    public void onNotificationFailed(java.util.function.BiConsumer<Notification, RuntimeException> cb) {
        this.onNotificationFailed = (n, e) -> {
            cb.accept(n, e);
            return false;
        };
    }

    /** Недавние страницы личного дневника — подмешиваются в контекст момента. */
    public void journal(java.util.function.Supplier<String> journalContext) {
        this.journalContext = journalContext == null ? () -> "" : journalContext;
    }

    /**
     * Вспоминание дневника к текущему контексту: раньше DiaryMemory
     * создавался, но к циклу не был подключён — автоматическое подмешивание
     * памяти молча не работало, оставался только #ask.
     */
    private java.util.function.Function<java.util.List<Message>, String> memoryRecall = context -> "";

    public void memoryRecall(java.util.function.Function<java.util.List<Message>, String> recall) {
        this.memoryRecall = recall == null ? context -> "" : recall;
    }

    public void outfitContext(java.util.function.Supplier<String> context) {
        outfitContext = context;
    }

    /** Состояние аккаунта: подписка и прочее, что не по её воле меняется. */
    public void accountContext(java.util.function.Supplier<String> context) {
        accountContext = context == null ? () -> "" : context;
    }

    /** Что открыто в браузере: дешёвый поставщик, зовётся на каждый момент. */
    public void browser(java.util.function.Supplier<String> context) {
        browserContext = context == null ? () -> "" : context;
    }

    /** Что уже созрело из её собственных отложенных возвратов. */
    public void reminders(java.util.function.Supplier<List<Notification>> reminders) {
        this.reminders = reminders == null ? List::of : reminders;
    }

    /** Внутренние порывы (InnerLife) и отложенные вкладки: живут независимо от Telegram. */
    private java.util.function.Supplier<List<Notification>> innerLife = List::of;

    public void innerLife(java.util.function.Supplier<List<Notification>> supplier) {
        this.innerLife = supplier == null ? List::of : supplier;
    }

    /** Активный момент кончился — Mood за усталость (подключается из RaineApp). */
    private java.util.function.Consumer<String> onActivityDone = what -> {};

    public void onActivityDone(java.util.function.Consumer<String> consumer) {
        this.onActivityDone = consumer == null ? what -> {} : consumer;
    }

    /** Нить предыдущего момента при переполнении: «ты была посреди этого». */
    private volatile String continuationNote = "";

    /**
     * Короткая сводка хвоста момента: последние действия и мысль —
     * без простыни, только нить, за которую можно схватиться.
     */
    private static String summarizeTail(List<Message> tail) {
        StringBuilder out = new StringBuilder();
        int budget = 900;
        for (int i = tail.size() - 1; i >= 0 && budget > 0; i--) {
            Message m = tail.get(i);
            if (m.content() == null || m.content().isBlank()) continue;
            String line = m.content().strip().replaceAll("\\s+", " ");
            int cut = Math.min(line.length(), 200);
            if (Character.isHighSurrogate(line.charAt(cut - 1))) cut--;
            String source = switch (m.role()) {
                case ASSISTANT -> "Private thought: ";
                case TOOL -> "Tool result: ";
                case null, default -> "Earlier context: ";
            };
            String piece = source + line.substring(0, cut);
            if (piece.length() + 2 > budget) break;
            out.insert(0, "- " + piece + "\n");
            budget -= piece.length() + 2;
            if (out.length() > 900) break;
        }
        return out.isEmpty() ? "(your recent actions are in the day's facts)" : out.toString();
    }

    public void nextReminderMillis(java.util.function.LongSupplier delay) {
        this.nextReminderMillis = delay;
    }

    /** Блок «что я умею прямо сейчас» — стикеры с ref, реакции, голосовое.
     *  Подставляется в конец контекста момента: в момент решения, а не в глубине промпта. */
    private java.util.function.Supplier<String> capabilities = () -> "";

    /** Что она видела в лентах — SocialMemory (подключается из RaineApp). */
    private java.util.function.Supplier<String> socialFeed = () -> "";

    public void socialFeed(java.util.function.Supplier<String> supplier) {
        this.socialFeed = supplier == null ? () -> "" : supplier;
    }

    /** Приснившееся этой ночью — факт её ночи, подключается из RaineApp. */
    private java.util.function.Supplier<String> dreams = () -> "";

    public void dreams(java.util.function.Supplier<String> supplier) {
        this.dreams = supplier == null ? () -> "" : supplier;
    }

    /** Её собственный ритм дня, выученный из архивов — Habits. */
    private java.util.function.Supplier<String> habits = () -> "";

    public void habits(java.util.function.Supplier<String> supplier) {
        this.habits = supplier == null ? () -> "" : supplier;
    }

    /** Что она замечает про свой день — SelfObservation. */
    private java.util.function.Supplier<String> selfObservation = () -> "";

    public void selfObservation(java.util.function.Supplier<String> supplier) {
        this.selfObservation = supplier == null ? () -> "" : supplier;
    }

    /**
     * Её собственные затеи — то, что она начала сама и ведёт неделями.
     * Стоит рядом с дневником, но выше изменчивых блоков: это часть её
     * личности, а не состояние текущей минуты.
     */
    private java.util.function.Supplier<String> intentions = () -> "";

    public void intentions(java.util.function.Supplier<String> supplier) {
        this.intentions = supplier == null ? () -> "" : supplier;
    }

    /** Тело: голод, сонливость, болезнь — состояние, а не расписание. */
    private java.util.function.Supplier<String> body = () -> "";

    public void body(java.util.function.Supplier<String> supplier) {
        this.body = supplier == null ? () -> "" : supplier;
    }

    /** Внутренняя погода: каприз, скука, стыд, тревога. */
    public void disposition(Disposition disposition) {
        this.disposition = disposition;
    }

    public void capabilities(java.util.function.Supplier<String> supplier) {
        this.capabilities = supplier == null ? () -> "" : supplier;
    }

    /** Отдых/сон перед очередным моментом (блокирует, пока она спит). */
    public void rest(Runnable restTick) {
        rest(restTick, null);
    }

    /** Отдых и отдельное пробуждение: важное сообщение не должно начинать новый сон. */
    public void rest(Runnable restTick, Runnable wakeHook) {
        this.restTick = restTick == null ? () -> {} : restTick;
        this.wakeHook = wakeHook == null ? () -> {} : wakeHook;
    }

    /** Остановка вызвана из самого цикла (фатальный сбой инструмента). */
    public boolean onLifeThread() {
        return lifeThread == Thread.currentThread();
    }

    public void shutdown() {
        stop();
        if (lifeThread == Thread.currentThread()) return;
        // с таймаутом: при зависшем браузерном действии вечное ожидание
        // подвешивало бы и остановку приложения
        awaitStopped(java.time.Duration.ofSeconds(30));
    }
}
