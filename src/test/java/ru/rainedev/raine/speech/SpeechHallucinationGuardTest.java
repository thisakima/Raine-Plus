package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Защита от выдуманного «услышанного».
 * <p>
 * Проверено на этом шлюзе: gemini-3.8-flash на двух секундах цифровой тишины
 * «слышит» «Yeah, yeah» или «Thank you», whisper на чистом тоне пишет
 * «Субтитры сделал DimaTorzok». Всё это ушло бы в дневник как факт разговора.
 * Поэтому тишину отсекаем до запроса, а заученные хвосты — после ответа.
 */
class SpeechHallucinationGuardTest {

    private static byte[] wav(short[] samples) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (short s : samples) {
            data.write(s & 0xFF);
            data.write((s >> 8) & 0xFF);
        }
        byte[] pcm = data.toByteArray();
        ByteBuffer out = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + pcm.length);
        out.put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(16_000).putInt(32_000).putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(pcm.length);
        out.put(pcm);
        return out.array();
    }

    private static short[] tone(int amplitude) {
        short[] samples = new short[16_000];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (amplitude * Math.sin(2 * Math.PI * 220 * i / 16_000));
        }
        return samples;
    }

    @Test
    void digitalSilenceIsNotWorthAsking() {
        assertTrue(SpeechToText.isSilent(wav(new short[16_000]), "audio/wav"),
                "две секунды нулей — слушать нечего");
        assertTrue(SpeechToText.isSilent(new byte[0], "audio/wav"));
        assertTrue(SpeechToText.isSilent(null, "audio/wav"));
    }

    @Test
    void realSoundIsNotSilence() {
        assertFalse(SpeechToText.isSilent(wav(tone(8000)), "audio/wav"),
                "обычный звук не должен считаться тишиной");
        // тихая речь у микрофона тоже не тишина
        assertFalse(SpeechToText.isSilent(wav(tone(400)), "audio/wav"),
                "тихий, но живой звук не должен отбрасываться");
    }

    @Test
    void compressedAudioIsJudgedByNonZeroBytes() {
        // битый ogg/сжатый поток, который не декодируется: остаётся байтовая эвристика
        byte[] ogg = new byte[2000];
        for (int i = 0; i < ogg.length; i += 7) {
            ogg[i] = (byte) (i % 251 + 1);
        }
        assertFalse(SpeechToText.isSilent(ogg, "audio/ogg"));
        assertTrue(SpeechToText.isSilent(new byte[2000], "audio/ogg"));
    }

    @Test
    void silentOpusIsActuallyDetected() throws Exception {
        // Валидный Ogg/Opus из нулевых отсчётов: заголовки и пакеты ненулевые,
        // поэтому байтовый счётчик считал его звуком. Декодируем в PCM.
        byte[] ogg = OggOpus.encode(new short[16_000], 16_000, 24_000);
        assertTrue(SpeechToText.isSilent(ogg, "audio/ogg"),
                "тихий Opus не должен доходить до модели");
    }

    @Test
    void captureWithTrailingSilenceIsStillSound() {
        // Запись из браузера: ролик кончился на восьмой секунде, а запись
        // шла пятнадцать. Хвост нулей не должен превращать живой звук в
        // «тишину» — иначе она решит, что в ролике ничего не было.
        short[] second = tone(4200);
        short[] clip = new short[16_000 * 15];
        for (int s = 0; s < 8; s++) {
            System.arraycopy(second, 0, clip, s * 16_000, 16_000);
        }
        assertFalse(SpeechToText.isSilent(wav(clip), "audio/wav"),
                "звук с тишиной в хвосте — всё ещё звук");
    }

    @Test
    void learnedWhisperTailsAreNotSpeech() {
        for (String ghost : new String[] {
                "Субтитры сделал DimaTorzok",
                "Продолжение следует...",
                "Спасибо за просмотр!",
                "Подписывайтесь на канал",
                "Thanks for watching",
                "Редактор субтитров А.Синецкая"}) {
            assertTrue(SpeechToText.isInventedTranscript(ghost), "не должно попасть в память: " + ghost);
        }
        assertTrue(SpeechToText.isInventedTranscript(""), "пустое — тоже не речь");
    }

    @Test
    void realSpeechPassesThrough() {
        for (String real : new String[] {
                "Привет, как дела? Я вчера ходила в кино с подругой.",
                "Да не, я дома сижу",
                "Thanks for the help, really"}) {
            assertFalse(SpeechToText.isInventedTranscript(real), "живая речь не должна теряться: " + real);
        }
    }

    @Test
    void realSpeechWithAnOutroPhraseIsNotAHallucination() {
        // Ролик, где автор в конце и правда говорит «спасибо за просмотр»:
        // раньше любая расшифровка с такой концовкой целиком считалась
        // заученным хвостом — и весь ролик оставался неуслышанным
        String real = "Сегодня я покажу, как собрать компьютер. Сначала ставим процессор в сокет, "
                + "потом память в первые два слота, и можно закреплять кулер. Спасибо за просмотр, "
                + "подписывайтесь на канал.";
        assertFalse(SpeechToText.isInventedTranscript(real), "настоящая речь с такой концовкой — не выдумка");

        // сам хвост, даже повторённый, — по-прежнему не речь
        assertTrue(SpeechToText.isInventedTranscript("Спасибо за просмотр. Спасибо за просмотр."));
        assertTrue(SpeechToText.isInventedTranscript("Спасибо за просмотр. Да."));
    }
}