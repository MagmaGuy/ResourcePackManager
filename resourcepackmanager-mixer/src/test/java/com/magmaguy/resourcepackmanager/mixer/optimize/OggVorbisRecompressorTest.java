package com.magmaguy.resourcepackmanager.mixer.optimize;

import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fixtures under {@code src/test/resources/sounds} were encoded by libvorbis through ffmpeg at quality 8. */
final class OggVorbisRecompressorTest {
    @Test
    void longStereoTrackComesOutSmallerWithTheSameLengthAndShape() throws Exception {
        byte[] source = fixture("stereo48_tones.ogg");

        byte[] result = OggVorbisRecompressor.recompress(source);

        assertTrue(result.length <= source.length * 0.9,
                "a twelve-second track at quality 8 must shrink by a tenth or more, was " + source.length
                        + " bytes and is " + result.length);
        OggVorbisRecompressor.Audio before = OggVorbisRecompressor.decode(source);
        OggVorbisRecompressor.Audio after = OggVorbisRecompressor.decode(result);
        assertNotNull(after, "the result must be a stream the decoder reads");
        assertEquals(2, after.channels());
        assertEquals(48000, after.sampleRate());
        assertEquals(12 * 48000, before.samples(), "the fixture is twelve seconds long");
        assertEquals(before.samples(), after.samples(), "not one sample longer or shorter");
    }

    @Test
    void theMusicItselfSurvives() throws Exception {
        byte[] source = fixture("stereo48_tones.ogg");
        OggVorbisRecompressor.Audio before = OggVorbisRecompressor.decode(source);
        OggVorbisRecompressor.Audio after = OggVorbisRecompressor.decode(OggVorbisRecompressor.recompress(source));

        // Lossy, so not equal, but the same signal: the difference must be far quieter than the music.
        for (int channel = 0; channel < 2; channel++) {
            double signal = 0;
            double noise = 0;
            for (int i = 0; i < before.samples(); i++) {
                double a = before.pcm()[channel][i];
                double difference = a - after.pcm()[channel][i];
                signal += a * a;
                noise += difference * difference;
            }
            double decibels = 10 * Math.log10(signal / noise);
            assertTrue(decibels > 12, "channel " + channel + " kept only " + decibels + " dB over the coding noise");
        }
    }

    @Test
    void tagsOfTheSourceAreKept() throws Exception {
        OggVorbisRecompressor.Audio after = OggVorbisRecompressor.decode(
                OggVorbisRecompressor.recompress(fixture("stereo48_tones.ogg")));

        assertTrue(after.comments().contains("title=Fixture"), "comments were " + after.comments());
    }

    @Test
    void shortSoundsAreLeftAlone() throws Exception {
        byte[] effect = fixture("stereo48_short.ogg");

        assertSame(effect, OggVorbisRecompressor.recompress(effect), "four seconds is a sound effect, not a soundtrack");
    }

    @Test
    void monoAndOtherSampleRatesAreLeftAlone() throws Exception {
        byte[] mono = fixture("mono44_tone.ogg");
        byte[] lowRate = fixture("stereo22_tones.ogg");

        assertNotNull(OggVorbisRecompressor.decode(mono), "the fixture itself must be readable");
        assertSame(mono, OggVorbisRecompressor.recompress(mono));
        assertSame(lowRate, OggVorbisRecompressor.recompress(lowRate));
    }

    @Test
    void trackAlreadyThisSmallIsNotEncodedAgain() throws Exception {
        byte[] once = OggVorbisRecompressor.recompress(fixture("stereo48_tones.ogg"));

        assertSame(once, OggVorbisRecompressor.recompress(once), "a second lossy pass for no gain only costs quality");
    }

    @Test
    void damagedAndForeignFilesAreLeftAlone() throws Exception {
        byte[] intact = fixture("stereo48_tones.ogg");
        byte[] truncated = new byte[intact.length / 2];
        System.arraycopy(intact, 0, truncated, 0, truncated.length);
        byte[] scrambled = intact.clone();
        for (int i = 4000; i < 9000; i++) scrambled[i] ^= 0x5A;
        byte[] notOgg = "not an ogg file at all".getBytes();
        byte[] empty = new byte[0];

        assertSame(truncated, OggVorbisRecompressor.recompress(truncated));
        assertSame(scrambled, OggVorbisRecompressor.recompress(scrambled));
        assertSame(notOgg, OggVorbisRecompressor.recompress(notOgg));
        assertSame(empty, OggVorbisRecompressor.recompress(empty));
    }

    @Test
    void sameInputAlwaysGivesTheSameBytes() throws Exception {
        byte[] source = fixture("stereo48_tones.ogg");

        assertArrayEquals(OggVorbisRecompressor.recompress(source), OggVorbisRecompressor.recompress(source.clone()));
    }

    @Test
    void aTrackLongerThanTheDecodeBudgetIsLeftAloneBeforeDecoding() throws Exception {
        byte[] source = fixture("stereo48_tones.ogg");
        long samples = 12L * 48000 * 2;

        assertTrue(OggVorbisRecompressor.plainlyOutOfScope(source, samples - 1),
                "its last page says it holds more samples than the budget");
        assertSame(source, OggVorbisRecompressor.recompress(source, samples - 1));
    }

    @Test
    void decodingStopsOnceTheBudgetIsReached() throws Exception {
        byte[] source = fixture("stereo48_tones.ogg");

        assertNull(OggVorbisRecompressor.decode(source, 12L * 48000 * 2 - 1));
        assertNotNull(OggVorbisRecompressor.decode(source, 12L * 48000 * 2));
    }

    @Test
    void theDefaultBudgetHoldsATrackOfAFewMinutesAndNoMore() {
        assertTrue(OggVorbisRecompressor.MAX_DECODED_SAMPLES >= 2L * 48000 * 150,
                "two and a half minutes of 48 kHz stereo must still be compressed");
        assertTrue(OggVorbisRecompressor.MAX_DECODED_SAMPLES * Float.BYTES <= 64L * 1024 * 1024,
                "one decoded copy stays within 64 MiB");
    }

    static byte[] fixture(String name) throws Exception {
        try (InputStream in = OggVorbisRecompressorTest.class.getResourceAsStream("/sounds/" + name)) {
            assertNotNull(in, "missing fixture " + name);
            return in.readAllBytes();
        }
    }
}
