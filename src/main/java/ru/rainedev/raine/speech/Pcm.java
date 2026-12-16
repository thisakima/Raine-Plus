package ru.rainedev.raine.speech;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Мелкая работа с сырым звуком: развернуть байты в отсчёты, свести каналы
 * в один и сменить частоту.
 * <p>
 * Нужно это там, где звук пришёл чужой — из видео он приходит стерео и на
 * своей частоте, а кодеку нужен моно-поток на одной из тех частот, которые
 * он знает.
 */
public final class Pcm {

    /**
     * Сколько периодов среза укладывается в половину окна. Шире — чище срез
     * и дольше счёт; на речи дальше этого разницы уже не слышно.
     */
    private static final int WINDOW = 16;

    /** На столько долей делится расстояние между соседними отсчётами. */
    private static final int PHASES = 512;

    private Pcm() {}

    /** Байты 16 бит со знаком — в отсчёты. */
    public static short[] fromBytes(byte[] pcm, ByteOrder order) {
        ByteBuffer buffer = ByteBuffer.wrap(pcm).order(order);
        short[] samples = new short[pcm.length / 2];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = buffer.getShort();
        }
        return samples;
    }

    /** Каналы идут вперемежку — усредняем их в один. */
    public static short[] mono(short[] interleaved, int channels) {
        if (channels <= 1) {
            return interleaved;
        }
        short[] mono = new short[interleaved.length / channels];
        for (int i = 0; i < mono.length; i++) {
            int sum = 0;
            for (int channel = 0; channel < channels; channel++) {
                sum += interleaved[i * channels + channel];
            }
            mono[i] = (short) (sum / channels);
        }
        return mono;
    }

    /**
     * Меняет частоту дискретизации.
     * <p>
     * Считается по окну соседей, а не по паре ближайших: при понижении частоты
     * простая интерполяция заворачивает высокие частоты в слышимый диапазон,
     * и речь начинает звенеть — распознаванию от такого только хуже.
     */
    public static short[] resample(short[] samples, int fromRate, int toRate) {
        if (fromRate == toRate || samples.length == 0) {
            return samples;
        }
        // нулевая или отрицательная частота даёт бесконечный step: длина выхода
        // вычислилась бы как Integer.MAX_VALUE (OOM или NegativeArraySizeException)
        if (fromRate <= 0 || toRate <= 0) {
            throw new IllegalArgumentException(
                    "Частоты дискретизации должны быть положительными: " + fromRate + " -> " + toRate);
        }
        double step = (double) fromRate / toRate;
        // при понижении частоты срезаем всё, чего новая частота уже не вмещает
        double cutoff = Math.min(1.0, 1.0 / step);
        // чем ниже срез, тем шире должно быть окно: узкое окно срезает нечисто,
        // и обрезанные высокие частоты возвращаются звоном
        int half = (int) Math.ceil(WINDOW / cutoff);
        int taps = 2 * half;
        double[][] weights = weights(cutoff, half);
        // приведение к int у пересчёта вверх может переполниться и дать
        // отрицательную длину; Math.max(1, …) тогда молча вернул бы один
        // отсчёт вместо звука — честнее отказаться
        long length = (long) (samples.length / step);
        if (length > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Пересчёт частоты дал бы слишком длинную дорожку: "
                    + length + " отсчётов");
        }
        short[] out = new short[(int) Math.max(1, length)];
        int last = samples.length - 1;

        for (int i = 0; i < out.length; i++) {
            // Позиция считается в double, а не в int: у длинной дорожки
            // (час на 48 кГц при понижении в шесть раз) i*step перерастает
            // Integer.MAX_VALUE, (int) center насыщается, и фильтр читает
            // не те отсчёты — звук в хвосте рассыпался в шум
            double center = i * step;
            long base = (long) center;
            // дробная часть в [0,1); clamp страхует от ровно 1.0 из-за
            // округления double у больших center
            int phase = (int) ((center - base) * PHASES);
            double[] row = weights[Math.clamp(phase, 0, PHASES - 1)];
            long first = base - half + 1;
            double sum = 0;

            for (int k = 0; k < taps; k++) {
                long at = first + k;
                // край окна — край записи: за пределами повторяем крайний отсчёт
                int index = at < 0 ? 0 : at > last ? last : (int) at;
                sum += row[k] * samples[index];
            }
            out[i] = (short) Math.clamp(Math.round(sum), Short.MIN_VALUE, Short.MAX_VALUE);
        }
        return out;
    }

    /**
     * Коэффициенты фильтра, посчитанные один раз на все отсчёты.
     * <p>
     * Считать их на лету — значит звать синус и косинус по три раза на каждый
     * отсчёт окна: минутная дорожка так пересчитывалась восемнадцать секунд.
     * Дробная часть позиции округляется до одной из {@value #PHASES} долей —
     * ошибка выходит меньше тысячной отсчёта, её не слышно.
     */
    private static double[][] weights(double cutoff, int half) {
        double[][] rows = new double[PHASES][2 * half];
        for (int phase = 0; phase < PHASES; phase++) {
            double fraction = (double) phase / PHASES;
            double sum = 0;
            for (int k = 0; k < rows[phase].length; k++) {
                double distance = fraction + half - 1 - k;
                double weight = sinc(cutoff * distance) * window(distance, half);
                rows[phase][k] = weight;
                sum += weight;
            }
            // громкость не должна зависеть от того, куда попал отсчёт
            if (sum != 0) {
                for (int k = 0; k < rows[phase].length; k++) {
                    rows[phase][k] /= sum;
                }
            }
        }
        return rows;
    }

    private static double sinc(double x) {
        if (x == 0) {
            return 1;
        }
        double pi = Math.PI * x;
        return Math.sin(pi) / pi;
    }

    /** Окно Блэкмана: без него края окна дают призвуки. */
    private static double window(double distance, int half) {
        if (Math.abs(distance) >= half) {
            return 0;
        }
        double x = (distance + half) / (2.0 * half);
        return 0.42 - 0.5 * Math.cos(2 * Math.PI * x) + 0.08 * Math.cos(4 * Math.PI * x);
    }
}
