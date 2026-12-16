package ru.rainedev.raine.speech;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusEncoder;
import java.util.Random;

/**
 * Превращает сырой звук в OGG/Opus — формат, который Telegram принимает
 * как голосовое, а распознавание речи понимает без уговоров.
 * <p>
 * Кодек и контейнер целиком свои: {@link OggOpusWriter} собирает страницы,
 * а кодирует чистый Java-порт libopus. Внешних программ нет сознательно —
 * иначе бот молча терял бы голос при переносе на машину без них.
 */
public final class OggOpus {

    /** Кадр в 20 мс — обычный для речи размер. */
    private static final int FRAME_MILLIS = 20;

    private static final int MAX_PACKET = 4000;

    private static final Random RANDOM = new Random();

    private OggOpus() {}

    /**
     * @param samples    отсчёты 16 бит, один канал
     * @param sampleRate частота; кодек принимает 8, 12, 16, 24 или 48 кГц
     * @param bitrate    сколько бит в секунду тратить
     */
    public static byte[] encode(short[] samples, int sampleRate, int bitrate) {
        if (samples == null || samples.length == 0) {
            // пустой звук дал бы корректный на вид контейнер без единого пакета:
            // Telegram принял бы его как «голосовое» и проиграл тишину
            throw new IllegalArgumentException("Нечего кодировать: пустой звук");
        }
        int channels = 1;
        int frameSamples = sampleRate * FRAME_MILLIS / 1000;

        try {
            // Режим VOIP выглядит уместнее для речи, но в этой сборке кодека он на
            // 24 кГц выдаёт тишину: пакеты формируются, длина правдоподобная, звука нет.
            // Проверено раскодированием — см. OggOpusWriterTest.
            OpusEncoder encoder = new OpusEncoder(sampleRate, channels, OpusApplication.OPUS_APPLICATION_AUDIO);
            encoder.setBitrate(bitrate);

            // pre-skip в OpusHead задаётся в отсчётах 48 кГц, а lookahead —
            // в отсчётах частоты входа
            int lookahead = encoder.getLookahead();
            int granulesPerSample = OggOpusWriter.granuleRate() / sampleRate;
            int preSkip = lookahead * granulesPerSample;
            OggOpusWriter ogg = new OggOpusWriter(sampleRate, channels, preSkip, RANDOM.nextInt());
            ogg.writeHeaders();

            byte[] packet = new byte[MAX_PACKET];
            int samplesPerFrameAt48k = frameSamples * granulesPerSample;
            long samplesThroughDelay = (long) samples.length + lookahead;
            for (long offset = 0; offset < samplesThroughDelay; offset += frameSamples) {
                short[] frame = new short[frameSamples];
                if (offset < samples.length) {
                    int available = Math.min(frameSamples, samples.length - (int) offset);
                    System.arraycopy(samples, (int) offset, frame, 0, available);
                }

                int length = encoder.encode(frame, 0, frameSamples, packet, 0, packet.length);
                byte[] encoded = new byte[length];
                System.arraycopy(packet, 0, encoded, 0, length);
                ogg.writePacket(encoded, samplesPerFrameAt48k);
            }
            // После задержки кодека должны прозвучать ровно исходные отсчёты.
            return ogg.finish(samplesThroughDelay * granulesPerSample);
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось закодировать звук: " + e.getMessage(), e);
        }
    }

    /**
     * Длительность готового OGG/Opus по самому контейнеру.
     * <p>
     * Считать по размеру файла и битрейту нельзя: битрейт переменный, и на
     * короткой реплике полоска голосового в Telegram показывала половину или
     * вовсе ноль. Granule последней страницы — точное число отсчётов 48 кГц
     * за вычетом pre-skip из OpusHead (RFC 7845).
     *
     * @return секунды; 0 — файл не разобрался
     */
    public static double durationSeconds(java.nio.file.Path file) {
        byte[] bytes;
        try {
            bytes = java.nio.file.Files.readAllBytes(file);
        } catch (java.io.IOException e) {
            return 0;
        }
        int preSkip = 0;
        boolean headSeen = false;
        long granule = 0;
        int at = 0;
        while (at + 27 <= bytes.length
                && bytes[at] == 'O' && bytes[at + 1] == 'g' && bytes[at + 2] == 'g' && bytes[at + 3] == 'S') {
            int segments = bytes[at + 26] & 0xFF;
            if (at + 27 + segments > bytes.length) break;
            // granule — 64 бита little-endian со смещения 6
            long pageGranule = pageGranule(bytes, at);
            // 0xFFFFFFFFFFFFFFFF — «granule неизвестен»: такую страницу не считаем
            if (pageGranule >= 0) {
                granule = Math.max(granule, pageGranule);
            }
            int bodySize = 0;
            for (int i = 0; i < segments; i++) bodySize += bytes[at + 27 + i] & 0xFF;
            int bodyAt = at + 27 + segments;
            int bodyEnd = Math.min(bytes.length, bodyAt + bodySize);
            if (!headSeen) {
                // OpusHead лежит в первой странице: pre-skip — два байта со смещения 10
                int head = indexOf(bytes, bodyAt, bodyEnd, "OpusHead");
                // именно bodyEnd, а не длина файла: pre-skip нельзя читать
                // из следующей страницы, если первая обрезана после OpusHead
                if (head >= 0 && head + 12 <= bodyEnd) {
                    preSkip = (bytes[head + 10] & 0xFF) | ((bytes[head + 11] & 0xFF) << 8);
                    headSeen = true;
                }
            }
            if (bodyEnd <= at) break;   // защита от зацикливания на битом файле
            at = bodyEnd;
        }
        if (!headSeen || granule <= preSkip) {
            return 0;
        }
        return (granule - preSkip) / (double) OggOpusWriter.granuleRate();
    }

    static long pageGranule(byte[] bytes, int page) {
        return java.nio.ByteBuffer.wrap(bytes, page + 6, Long.BYTES)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong();
    }

    private static int indexOf(byte[] bytes, int from, int to, String needle) {
        outer:
        for (int at = from; at + needle.length() <= to; at++) {
            for (int i = 0; i < needle.length(); i++) {
                if (bytes[at + i] != (byte) needle.charAt(i)) continue outer;
            }
            return at;
        }
        return -1;
    }
}
