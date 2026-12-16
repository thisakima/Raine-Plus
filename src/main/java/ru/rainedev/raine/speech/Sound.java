package ru.rainedev.raine.speech;

import io.github.jaredmdobson.concentus.OpusDecoder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.jcodec.common.AudioCodecMeta;
import org.jcodec.common.DemuxerTrack;
import org.jcodec.common.io.ByteBufferSeekableByteChannel;
import org.jcodec.common.model.AudioBuffer;
import org.jcodec.common.model.Packet;
import org.jcodec.containers.mp3.MPEGAudioDemuxer;
import org.jcodec.codecs.mpa.Mp3Decoder;

/**
 * Приводит ответ синтеза к отсчётам, каким бы он ни пришёл.
 * <p>
 * Просить у эндпоинта конкретный формат и верить, что пришёл именно он, —
 * верный способ тихо получить шум: mp3, прочитанный как отсчёты, звучит
 * ровной помехой и уезжает в Telegram как будто так и задумано. Поэтому
 * разбирается то, что реально пришло; всё читается своим: WAV — своим
 * разбором, mp3 — jcodec'ом (он и видео читает), OGG/Opus — concentus'ом,
 * который и кодирует наши голосовые.
 */
public final class Sound {

    private Sound() {}

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Sound.class);

    /**
     * @param body        ответ синтеза
     * @param contentType что эндпоинт назвал в заголовке; может быть пустым
     * @param targetRate  частота, на которой дальше работает кодек
     */
    public static short[] decode(byte[] body, String contentType, int targetRate) {
        String type = contentType == null ? "" : contentType.toLowerCase(java.util.Locale.ROOT);
        if (type.contains("aac") || type.contains("flac")) {
            throw new IllegalStateException("Синтез вернул " + contentType + " — такой звук читать нечем");
        }
        try {
            if (type.contains("mpeg") || type.contains("mp3") || looksLikeMp3(body)) return mp3(body, targetRate);
            if (type.contains("wav") || isWav(body)) return wav(body, targetRate);
            if (type.contains("ogg") || type.contains("opus") || isOgg(body)) return ogg(body, targetRate);
        } catch (IOException | RuntimeException unsupported) {
            // нераспознанный мусор как «сырые отсчёты» уезжал бы в трубку
            // шумом: ошибка честнее
            throw new IllegalStateException("Ответ синтеза не распознан: " + unsupported.getMessage(), unsupported);
        }
        if (type.contains("json") || type.startsWith("text/")
                || (type.isBlank() || type.contains("octet-stream")) && looksLikeText(body)) {
            // гейтвей ответил 200 с текстом (JSON-ошибка и т. п.): как сырые
            // отсчёты он превратился бы в секунду ровного шума
            throw new IllegalStateException("Ответ синтеза не распознан: пришёл текст, а не звук"
                    + (type.isBlank() ? "" : " (" + type + ")"));
        }
        if (isMp4(body) || isAdts(body)) {
            // AAC/MP4 без заголовка Content-Type: сырые отсчёты из него —
            // ровный шум, а не голос
            throw new IllegalStateException("Синтез вернул MP4/AAC — такой звук читать нечем");
        }
        // Сырые отсчёты OpenAI-совместимого /audio/speech всегда 24 кГц,
        // что бы ни стояло в voice_sample_rate: без пересчёта голос ускорялся
        // и поднимался на полтора тона
        short[] raw = pcm(body);
        return targetRate > 0 && targetRate != PCM_RATE ? Pcm.resample(raw, PCM_RATE, targetRate) : raw;
    }

    /** Частота сырых pcm-отсчётов у OpenAI-совместимого синтеза. */
    private static final int PCM_RATE = 24_000;

    /**
     * Ответ похож на текст, а не на сырые отсчёты. Одного первого байта
     * мало: у валидного PCM младший байт первого отсчёта тоже иногда 0x7B
     * или 0x5B, и голосовое терялось с «пришёл текст». Требуем короткое
     * тело, валидный UTF-8 и почти полностью печатное содержимое.
     */
    private static boolean looksLikeText(byte[] body) {
        // Текстовые ошибки шлюза короткие; сырые отсчёты — куда длиннее.
        // Первый байт больше не решает: раньше PCM с младшим байтом 0x7B/0x5B
        // принимался за JSON и голосовое терялось. Печатное содержимое и
        // валидный UTF-8 — куда надёжнее одного байта.
        if (body.length == 0 || body.length > 4096) {
            return false;
        }
        try {
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            String text = decoder.decode(ByteBuffer.wrap(body)).toString();
            long printable = text.codePoints()
                    .filter(c -> c >= 0x20 || c == '\n' || c == '\r' || c == '\t').count();
            return printable * 100L >= (long) text.codePointCount(0, text.length()) * 98;
        } catch (java.nio.charset.CharacterCodingException invalid) {
            return false;
        }
    }

    /** MP4/MOV: сигнатура «ftyp» на смещении 4. */
    private static boolean isMp4(byte[] body) {
        return body.length >= 8 && body[4] == 'f' && body[5] == 't' && body[6] == 'y' && body[7] == 'p';
    }

    /**
     * ADTS (сырой AAC): syncword 0xFFF, layer=00. Требуем два подряд
     * правдоподобных кадра: одиночное совпадение двух байт встречается и в
     * обычном PCM, а два кадра подряд — уже практически исключено.
     */
    private static boolean isAdts(byte[] body) {
        int at = 0;
        int frames = 0;
        while (at + 7 <= body.length && frames < 2) {
            if ((body[at] & 0xFF) != 0xFF || (body[at + 1] & 0xF6) != 0xF0) {
                return false;
            }
            int length = ((body[at + 3] & 0x03) << 11)
                    | ((body[at + 4] & 0xFF) << 3)
                    | ((body[at + 5] & 0xFF) >> 5);
            if (length < 7 || at + length > body.length) {
                return false;
            }
            at += length;
            frames++;
        }
        return frames >= 2 || (frames == 1 && at == body.length);
    }

    /** Сырые 16-бит отсчёты — то, что отдаёт OpenAI с response_format=pcm. */
    public static short[] pcm(byte[] body) {
        return Pcm.fromBytes(body, ByteOrder.LITTLE_ENDIAN);
    }

    /**
     * Разбирает WAV и приводит его к тому, с чем работает кодек: моно и
     * целевая частота. Fish Audio присылает именно такой.
     */
    public static short[] wav(byte[] bytes, int targetRate) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 44
                || buffer.get(0) != 'R' || buffer.get(1) != 'I' || buffer.get(2) != 'F' || buffer.get(3) != 'F'
                || buffer.get(8) != 'W' || buffer.get(9) != 'A' || buffer.get(10) != 'V' || buffer.get(11) != 'E') {
            throw new IllegalStateException("Fish Audio вернул не WAV");
        }

        int channels = 0;
        int sampleRate = 0;
        int dataOffset = 0;
        int dataSize = 0;
        int offset = 12;
        while (offset + 8 <= bytes.length) {
            String name = new String(bytes, offset, 4, StandardCharsets.US_ASCII);
            int size = buffer.getInt(offset + 4);
            if (name.equals("fmt ")) {
                // Обрезанный/битый fmt: без проверки границ getShort читал
                // байты следующего чанка или ронял BufferUnderflowException.
                if (size < 16 || (long) offset + 8 + size > bytes.length) {
                    throw new IllegalStateException("WAV: битый fmt-чанк");
                }
                int format = buffer.getShort(offset + 8) & 0xFFFF;
                channels = buffer.getShort(offset + 10) & 0xFFFF;
                sampleRate = buffer.getInt(offset + 12);
                int bits = buffer.getShort(offset + 22) & 0xFFFF;
                // 0xFFFE — WAVE_FORMAT_EXTENSIBLE: тоже бывает 16-бит PCM, и
                // его отдают некоторые TTS-шлюзы. Подформат — первые два байта
                // GUID расширения (0x0001 = PCM); смещение от начала fmt-данных
                boolean extensiblePcm = format == 0xFFFE && size >= 40
                        && (buffer.getShort(offset + 8 + 24) & 0xFFFF) == 1;
                if ((format != 1 && !extensiblePcm) || bits != 16) {
                    throw new IllegalStateException(
                            "WAV не 16-бит PCM (format %d, %d бит)".formatted(format, bits));
                }
            } else if (name.equals("data")) {
                dataOffset = offset + 8;
                // долгая арифметика: у битого чанка size около Integer.MAX_VALUE
                // int-сумма переполнилась бы в отрицательное и обманула бы проверку
                // size == 0 — маркер «размер неизвестен» (потоковый WAV Fish),
                // а не пустой звук: весь остаток файла и есть данные.
                if (size > 0 && (long) offset + 8 + size <= bytes.length) {
                    // правдоподобный размер — верим ему: после data бывают
                    // служебные чанки (LIST, id3), и их байты не звук
                    dataSize = size;
                } else {
                    // Fish отдаёт потоковый WAV: размера заранее не знает и
                    // пишет мусор вместо него. Считаем по фактической длине.
                    dataSize = bytes.length - dataOffset;
                }
                // при size=0 дальше идут сами отсчёты, а не чанки: иначе
                // PCM читался бы с шагом 8 байт и портился/отвергался
                if (size == 0) {
                    break;
                }
            }
            if (size < 0 || (long) offset + 8 + size > bytes.length) {
                break;
            }
            offset += 8 + size + (size & 1);
        }

        // Частота из чужого заголовка — не доверенное число: 2e9 превращало
        // ресемплер в массив весов на гигабайты (OOM), десятки каналов — в
        // бессмысленный микс. Реальные WAV лежат далеко внутри этих границ.
        if (channels < 1 || channels > 8 || sampleRate < 1000 || sampleRate > 384_000 || dataOffset == 0) {
            throw new IllegalStateException("WAV без звуковых данных");
        }
        short[] samples = Pcm.fromBytes(java.util.Arrays.copyOfRange(bytes, dataOffset, dataOffset + dataSize),
                ByteOrder.LITTLE_ENDIAN);
        short[] mono = Pcm.mono(samples, channels);
        return Pcm.resample(mono, sampleRate, targetRate);
    }

    /**
     * mp3 читается jcodec'ом: он уже в проекте ради кадров из видео.
     * Размер кадра заранее неизвестен, поэтому выходной буфер берётся
     * с запасом — самый большой кадр Layer III это 1152 отсчёта.
     */
    public static short[] mp3(byte[] bytes, int targetRate) throws IOException {
        try (ByteBufferSeekableByteChannel channel =
                     ByteBufferSeekableByteChannel.readFromByteBuffer(ByteBuffer.wrap(bytes))) {
            MPEGAudioDemuxer demuxer = new MPEGAudioDemuxer(channel);
            // без звуковых дорожек get(0) бросает IndexOutOfBounds, а не
            // возвращает null — сообщение об ошибке было бы невнятным
            if (demuxer.getAudioTracks().isEmpty()) {
                throw new IllegalStateException("mp3 без звуковой дорожки");
            }
            DemuxerTrack track = demuxer.getAudioTracks().get(0);
            Mp3Decoder decoder = new Mp3Decoder();
            Packet first = track.nextFrame();
            if (first == null) {
                throw new IllegalStateException("mp3 без кадров");
            }
            AudioCodecMeta meta = decoder.getCodecMeta(first.getData().duplicate());
            if (meta == null) {
                throw new IllegalStateException("mp3 без описания кадра");
            }
            int rate = meta.getSampleRate();
            int channels = meta.getChannelCount();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            // буфер переиспользуется на каждый кадр: новый 64-килобайтный
            // ByteBuffer на кадр — сотни лишних аллокаций на длинном mp3
            ByteBuffer decodeBuffer = ByteBuffer.allocate(65536);
            Packet packet = first;
            while (packet != null) {
                decodeBuffer.clear();
                AudioBuffer frame = decoder.decodeFrame(packet.getData(), decodeBuffer);
                if (frame != null) {
                    ByteBuffer samples = frame.getData();
                    // копируем от текущей позиции буфера: array() отдаёт весь
                    // массив, а данные кадра начинаются не всегда с нуля
                    ByteBuffer slice = samples.duplicate();
                    byte[] chunk = new byte[slice.remaining()];
                    slice.get(chunk);
                    out.write(chunk);
                }
                packet = track.nextFrame();
            }
            short[] decoded = Pcm.fromBytes(out.toByteArray(), ByteOrder.LITTLE_ENDIAN);
            short[] mono = Pcm.mono(decoded, channels);
            return Pcm.resample(mono, rate, targetRate);
        }
    }

    /**
     * OGG/Opus: страницы, внутри них пакеты с lacing-таблицей. Декодер берём
     * на целевой частоте — сам сводит 48 кГц к той, что нужна кодеку.
     */
    public static short[] ogg(byte[] bytes, int targetRate) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int channels = 1;
        int preSkip = 0;
        OpusDecoder decoder = null;
        boolean headSeen = false;
        long startGranule = -1;
        long endGranule = -1;
        int at = 0;
        // буфер пакета живёт через страницы: opus-пакет имеет право
        // продолжаться на следующей странице OGG (последний сегмент с
        // lacing 255 на границе), и обрывать его здесь — щелчок в звуке
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        while (at + 27 <= bytes.length && isOggAt(bytes, at)) {
            int segments = bytes[at + 26] & 0xFF;
            if (at + 27 + segments > bytes.length) {
                throw new IOException("OGG: таблица сегментов выходит за конец файла");
            }
            int bodySize = 0;
            for (int i = 0; i < segments; i++) {
                bodySize += bytes[at + 27 + i] & 0xFF;
            }
            int bodyAt = at + 27 + segments;
            boolean completePage = bodySize <= bytes.length - bodyAt;
            int bodyEnd = bodyAt + Math.min(bodySize, bytes.length - bodyAt);

            if (decoder == null) {
                int head = indexOf(bytes, bodyAt, bodyEnd, "OpusHead");
                if (head >= 0 && head + 12 <= bodyEnd) {
                    channels = bytes[head + 9] & 0xFF;
                    preSkip = (bytes[head + 10] & 0xFF) | ((bytes[head + 11] & 0xFF) << 8);
                    headSeen = true;
                }
                // Vorbis/другой кодек в OGG: раньше декодер всё равно
                // создавался, каждый пакет падал, и метод возвращал пустой
                // массив как «успех» — в трубке была тишина. Честная ошибка
                // уводит вызывающего на запасной путь.
                if (!headSeen) {
                    throw new IllegalStateException("OGG без заголовка OpusHead");
                }
                // Opus знает только моно и стерео: ноль из битого заголовка
                // роняет конструктор декодера, а 3+ читается как мусор
                if (channels < 1 || channels > 2) {
                    channels = 1;
                }
                try {
                    decoder = new OpusDecoder(targetRate, channels);
                } catch (Exception e) {
                    throw new IOException("Декодер opus не поднялся", e);
                }
            }

            int pos = bodyAt;
            int beforePage = out.size();
            for (int i = 0; i < segments; i++) {
                int lacing = bytes[at + 27 + i] & 0xFF;
                if (lacing > bodyEnd - pos) break;
                packet.write(bytes, pos, lacing);
                pos += lacing;
                if (lacing == 255) continue; // пакет продолжается на следующем сегменте
                byte[] data = packet.toByteArray();
                packet.reset();
                // Пустой пакет (lacing 0 / обрезанная страница) — не звук.
                // Декодер на data_len=0 включает PLC и дорисовывает до
                // frame_size «утешительного» звука; в трубке это лишний шум.
                if (data.length == 0 || indexOf(data, 0, Math.min(8, data.length), "OpusHead") == 0
                        || indexOf(data, 0, Math.min(8, data.length), "OpusTags") == 0) {
                    continue;
                }
                // concentus, как и libopus, ждёт frame_size В ОТСЧЁТАХ НА
                // КАНАЛ, а не общий размер интерливленного буфера: для стерео
                // старый decoded.length (вдвое больше) писал за границу.
                int frameSize = Math.max(1, targetRate * 120 / 1000);
                short[] decoded = new short[Math.max(1, channels) * frameSize];
                int count;
                try {
                    count = decoder.decode(data, 0, data.length, decoded, 0, frameSize, false);
                } catch (Exception e) {
                    // С повреждённым пакетом остальной звук всё ещё можно вернуть.
                    continue;
                }
                // count — отсчёты на канал; в интерливленном буфере их count × channels
                int samplesToWrite = Math.min(count * Math.max(1, channels), decoded.length);
                for (int s = 0; s < samplesToWrite; s++) {
                    out.write(decoded[s] & 0xFF);
                    out.write((decoded[s] >> 8) & 0xFF);
                }
            }
            if (completePage) {
                boolean last = (bytes[at + 5] & 0x04) != 0;
                long granule = OggOpus.pageGranule(bytes, at);
                if (startGranule < 0 && out.size() > beforePage && granule >= 0) {
                    long decodedThroughPage = (long) out.size() / (2 * channels)
                            * (OggOpusWriter.granuleRate() / targetRate);
                    startGranule = Math.max(0, granule - decodedThroughPage);
                }
                if (last && granule >= 0) endGranule = granule;
            }
            // незавершённый пакет в конце страницы доживёт до следующей;
            // сбрасываем только в конце всего потока — там его уже не дождаться
            at = bodyEnd;
        }

        if (decoder == null) {
            throw new IllegalStateException("OGG без заголовка OpusHead");
        }
        short[] samples = Pcm.fromBytes(out.toByteArray(), ByteOrder.LITTLE_ENDIAN);
        short[] mono = Pcm.mono(samples, channels);
        // разогрев декодера — первые отсчёты не звук, их выбрасываем.
        // Длинная арифметика: preSkip из чужого заголовка — 16 бит, и произведение
        // с частотой 48 кГц переполняло int, давая отрицательный индекс
        int warm = (int) Math.min(mono.length, (long) preSkip * targetRate / 48_000);
        int end = mono.length;
        if (endGranule >= 0) {
            long decodedEnd = (endGranule - Math.max(0, startGranule))
                    / (OggOpusWriter.granuleRate() / targetRate);
            end = Math.clamp(decodedEnd, warm, mono.length);
        }
        return warm == 0 && end == mono.length ? mono : java.util.Arrays.copyOfRange(mono, warm, end);
    }

    private static boolean isOggAt(byte[] bytes, int at) {
        return bytes[at] == 'O' && bytes[at + 1] == 'g' && bytes[at + 2] == 'g' && bytes[at + 3] == 'S';
    }

    private static boolean isOgg(byte[] bytes) {
        return bytes.length >= 4 && isOggAt(bytes, 0);
    }

    private static boolean isWav(byte[] bytes) {
        return bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E';
    }

    /**
     * Начинается ли ответ с mp3. Заголовок кадра проверяется по битам: у
     * случайных отсчётов совпадение синхрослова возможно, а вот версия,
     * слой и индекс битрейта — уже нет.
     */
    private static boolean looksLikeMp3(byte[] bytes) {
        if (bytes.length >= 3 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') {
            return true;
        }
        if (bytes.length < 4) {
            return false;
        }
        int sync = bytes[0] & 0xFF;
        int flags = bytes[1] & 0xFF;
        int version = (flags >> 3) & 0x03;      // 00 = MPEG 2.5, 01 — зарезервировано
        int layer = (flags >> 1) & 0x03;        // 0 — зарезервировано
        int bitrate = (bytes[2] >> 4) & 0x0F;   // 0 и 15 — не бывает
        int rate = (bytes[2] >> 2) & 0x03;      // 3 — зарезервировано
        return sync == 0xFF && version != 1 && layer != 0 && bitrate != 0 && bitrate != 15 && rate != 3;
    }

    private static int indexOf(byte[] bytes, int from, int to, String needle) {
        outer:
        for (int at = from; at + needle.length() <= to; at++) {
            for (int i = 0; i < needle.length(); i++) {
                if (bytes[at + i] != (byte) needle.charAt(i)) {
                    continue outer;
                }
            }
            return at;
        }
        return -1;
    }
}
