import java.io.File

plugins {
    application
}

group = "ru.rainedev"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    implementation(platform("it.tdlight:tdlight-java-bom:3.5.9+td.1.8.68"))
    implementation("it.tdlight:tdlight-java")
    // Нативы под конкретную платформу. gnu_ssl3 — glibc + OpenSSL 3.x.
    // Для другой архитектуры меняется только classifier.
    implementation("it.tdlight:tdlight-natives:4.0.597:linux_amd64_gnu_ssl3")

    implementation("ch.qos.logback:logback-classic:1.5.38")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.22.1")
    // чистый Java-порт libopus: голосовые кодируются без внешних программ
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    // Чистый Java-декодер AAC: звук из видео слышен без внешних программ.
    // ВАЖНО: объявлен ДО jcodec и обязан там остаться. Внутри jcodec лежит своя
    // копия того же jaad, только древняя, и она берёт верх, если оказывается
    // в пути раньше. Молча: код собирается, кадры «декодируются», а на выходе
    // ровная тишина. Форк выбран этот же по той же причине — у de.sfuhrm:jaad
    // 0.8.7 (тоже потомок той древней версии) тишина ровно та же.
    implementation("com.tianscar.javasound:jaad:0.9.4")
    // чистый Java-декодер видео: кадры извлекаются без внешних программ
    implementation("org.jcodec:jcodec:0.2.5")
    implementation("org.jcodec:jcodec-javase:0.2.5")

    // интерактивная консольная панель: вкладки, кнопки, поддержка мыши
    implementation("com.googlecode.lanterna:lanterna:3.1.3")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "ru.rainedev.raine.Main"
}

distributions {
    main {
        contents {
            from("config.properties.example", "requirements-calls.txt", "call_bridge.py", "firefox_bridge.py")
            from("prompts-example") { into("prompts-example") }
            from("scripts") {
                include("call-bridge.sh", "camoufox-login.sh", "camoufox-login.py")
                into("scripts")
            }
        }
    }
}

// Промпты-образцы едут внутри сборки: если рядом с ботом промптов не окажется,
// он выложит их из себя и запустится, а не упадёт на первом же файле.
// Живые промпты лежат рядом в prompts/ и в репозиторий не попадают —
// характер получается личным делом каждого.
tasks.processResources {
    from("prompts-example") { into("prompts") }
}

tasks.test {
    useJUnitPlatform {
        // тесты, которые ходят в сеть и тратят токены, по умолчанию не гоняем
        excludeTags("integration")
    }
    // TDLib грузится через System.loadLibrary — с JDK 24+ это требует явного разрешения
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Python-тесты моста звонков: без этого они лежали в src/test/python и
    // не запускались ни разу — ни здесь, ни в CI. Мост живёт отдельным
    // процессом, и его логика (потоковый ответ, перебивание, тишина в группе)
    // проверялась бы только руками.
    finalizedBy("pythonTests")
}

// Тесты не должны писать в настоящий logs/llm: журнал расшифровок — рабочие
// данные, а его trim() удаляет старые записи. Свойство читает Transcript.
tasks.withType<Test>().configureEach {
    systemProperty("raine.transcript", "false")
    systemProperty("java.awt.headless", "true")
}

/**
 * Тесты Python-моста (call_bridge.py) через unittest из стандартной
 * библиотеки: pytest в окружении нет, а unittest есть всегда.
 * Нет интерпретатора Python — задача пропускается с предупреждением,
 * а не валит сборку: Java-часть от него не зависит.
 */
tasks.register<Exec>("pythonTests") {
    description = "Тесты Python-моста звонков (unittest)."
    group = "verification"
    workingDir = projectDir
    // PATH — обычное место python3. Раньше кандидат "python3" проверялся как
    // файл в корне проекта (его там нет), и на машине без venv и без
    // /usr/bin/python3 тесты молча пропускались.
    val pathPython = System.getenv("PATH").orEmpty()
        .split(File.pathSeparator)
        .filter { it.isNotBlank() }
        .map { File(it, "python3") }
        .firstOrNull { it.isFile && it.canExecute() }
        ?.absolutePath
    val candidates = listOfNotNull(
        file("venv_calls/bin/python").takeIf { it.isFile && it.canExecute() }?.absolutePath,
        file("/usr/bin/python3").takeIf { it.isFile && it.canExecute() }?.absolutePath,
        pathPython,
    )
    val script = candidates.firstOrNull() ?: "python3"
    commandLine(script, "-m", "unittest", "discover", "-s", "src/test/python", "-p", "test_*.py")
    isIgnoreExitValue = false
    onlyIf {
        candidates.isNotEmpty() &&
            (file("src/test/python").listFiles()?.any { it.name.startsWith("test_") && it.name.endsWith(".py") } == true)
    }
}

tasks.register<Test>("integrationTest") {
    description = "Тесты, обращающиеся к настоящему LLM-эндпоинту."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    systemProperty("raine.diary", providers.systemProperty("raine.diary").getOrElse(""))
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    outputs.upToDateWhen { false }
}

tasks.named<JavaExec>("run") {
    // авторизация в TDLib идёт через ввод кода из Telegram в консоль
    standardInput = System.`in`
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // -Praine.tdlib.verbosity=3 — когда надо увидеть, что приходит с сервера
    systemProperty("raine.tdlib.verbosity",
            providers.gradleProperty("raine.tdlib.verbosity").getOrElse("1"))
    // -Praine.log=DEBUG — подробности отсева входящих и замеры памяти
    systemProperty("raine.log", providers.gradleProperty("raine.log").getOrElse("INFO"))
}

tasks.named<CreateStartScripts>("startScripts") {
    defaultJvmOpts = listOf("--enable-native-access=ALL-UNNAMED")
}
