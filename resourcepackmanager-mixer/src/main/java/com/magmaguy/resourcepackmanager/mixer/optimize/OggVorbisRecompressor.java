package com.magmaguy.resourcepackmanager.mixer.optimize;

import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;
import org.xiph.libogg.ogg_packet;
import org.xiph.libogg.ogg_page;
import org.xiph.libogg.ogg_stream_state;
import org.xiph.libvorbis.vorbis_block;
import org.xiph.libvorbis.vorbis_comment;
import org.xiph.libvorbis.vorbis_dsp_state;
import org.xiph.libvorbis.vorbis_info;
import org.xiph.libvorbis.vorbisenc;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Lossy recompression of soundtracks: a long stereo Ogg Vorbis track is decoded and encoded again at a lower
 * quality, the one MagmaGuy could not tell from the original in a blind test (libvorbis quality 0.25, about
 * 67 kbit/s at 48 kHz).
 *
 * <p>It only touches what the bundled encoder handles and what is worth it: stereo at 40 to 50 kHz, ten seconds
 * or longer, and only when the result is at least a tenth smaller. Short sounds are effects, where the saving is
 * small and a second lossy pass is most audible. Everything else, and anything that fails to decode, is returned
 * as it came. Length, channels, sample rate and tags are kept.</p>
 *
 * <p>The decoder is JOrbis; the encoder is Xiph's Java port of libvorbis 1.1.2 under {@code org.xiph}.</p>
 */
public final class OggVorbisRecompressor {
    /** {@code vorbis_encode_init_vbr} quality, a tenth of the familiar {@code -q} number. */
    static final float QUALITY = 0.025f;
    private static final double MINIMUM_SECONDS = 10;
    private static final double REQUIRED_RATIO = 0.9;
    private static final int MINIMUM_RATE = 40_000;
    private static final int MAXIMUM_RATE = 50_000;
    private static final int ENCODER_BLOCK = 1024;
    /**
     * Most decoded samples, all channels together, held for one track: 64 MiB as floats, a little under three
     * minutes of 48 kHz stereo. A longer track is published as it came.
     */
    static final long MAX_DECODED_SAMPLES = 1L << 24;
    /** One track at a time: a minute of stereo audio is tens of megabytes as samples. */
    private static final Object LOCK = new Object();

    private OggVorbisRecompressor() {
    }

    /** Decoded audio: {@code pcm[channel][sample]} in -1..1, and the stream's tags as {@code KEY=value}. */
    record Audio(int channels, int sampleRate, int samples, float[][] pcm, List<String> comments) {
    }

    /**
     * Safe to call from several threads at once.
     *
     * @return a smaller stream of the same music, or {@code ogg} itself when it is left alone
     */
    public static byte[] recompress(byte[] ogg) {
        return recompress(ogg, MAX_DECODED_SAMPLES);
    }

    static byte[] recompress(byte[] ogg, long maxSamples) {
        if (ogg == null || ogg.length < 4 || ogg[0] != 'O' || ogg[1] != 'g' || ogg[2] != 'g' || ogg[3] != 'S') return ogg;
        if (plainlyOutOfScope(ogg, maxSamples)) return ogg;
        synchronized (LOCK) {
            try {
                Audio audio = decode(ogg, maxSamples);
                if (audio == null || audio.channels() != 2) return ogg;
                if (audio.sampleRate() < MINIMUM_RATE || audio.sampleRate() > MAXIMUM_RATE) return ogg;
                if (audio.samples() < MINIMUM_SECONDS * audio.sampleRate()) return ogg;
                byte[] candidate = encode(audio);
                if (candidate == null || candidate.length > ogg.length * REQUIRED_RATIO) return ogg;
                int channels = audio.channels();
                int sampleRate = audio.sampleRate();
                int samples = audio.samples();
                audio = null; // the check below decodes a second copy; never hold both
                Audio check = decode(candidate, maxSamples);
                boolean sameShape = check != null && check.channels() == channels
                        && check.sampleRate() == sampleRate && check.samples() == samples;
                return sameShape ? candidate : ogg;
            } catch (RuntimeException | OutOfMemoryError unusable) {
                return ogg;
            }
        }
    }

    /**
     * Reads the shape of the stream from its first and last pages, without decoding, to turn away the many short or
     * mono sounds of a pack quickly. Anything it cannot read this way is left for the full decode to judge.
     */
    static boolean plainlyOutOfScope(byte[] ogg, long maxSamples) {
        // First page: 27 header bytes, the segment table, then the identification packet "\1vorbis".
        if (ogg.length < 58) return false;
        int packet = 27 + (ogg[26] & 0xFF);
        if (packet + 16 > ogg.length || ogg[packet] != 1 || ogg[packet + 1] != 'v' || ogg[packet + 6] != 's') return false;
        int channels = ogg[packet + 11] & 0xFF;
        long rate = littleEndian(ogg, packet + 12, 4);
        if (channels != 2 || rate < MINIMUM_RATE || rate > MAXIMUM_RATE) return true;
        // Last page: its granule position is the number of samples in the stream.
        for (int at = ogg.length - 27; at >= 0; at--) {
            if (ogg[at] != 'O' || ogg[at + 1] != 'g' || ogg[at + 2] != 'g' || ogg[at + 3] != 'S') continue;
            long samples = littleEndian(ogg, at + 6, 8);
            if (samples > 0 && samples > maxSamples / channels) return true;
            return samples > 0 && samples < MINIMUM_SECONDS * rate;
        }
        return false;
    }

    private static long littleEndian(byte[] data, int offset, int length) {
        long value = 0;
        for (int i = length - 1; i >= 0; i--) value = value << 8 | data[offset + i] & 0xFF;
        return value;
    }

    /** The whole stream as samples, or {@code null} when it is not one plain Vorbis stream that decodes cleanly. */
    static Audio decode(byte[] ogg) {
        return decode(ogg, MAX_DECODED_SAMPLES);
    }

    static Audio decode(byte[] ogg, long maxSamples) {
        try {
            return decodeChecked(ogg, maxSamples);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static Audio decodeChecked(byte[] ogg, long maxSamples) {
        SyncState sync = new SyncState();
        StreamState stream = new StreamState();
        Page page = new Page();
        Packet packet = new Packet();
        Info info = new Info();
        Comment comment = new Comment();
        DspState dsp = new DspState();
        Block block = new Block(dsp);

        sync.init();
        int offset = sync.buffer(ogg.length);
        System.arraycopy(ogg, 0, sync.data, offset, ogg.length);
        sync.wrote(ogg.length);

        if (sync.pageout(page) != 1) return null;
        int serial = page.serialno();
        stream.init(serial);
        info.init();
        comment.init();
        if (stream.pagein(page) < 0 || stream.packetout(packet) != 1) return null;
        if (info.synthesis_headerin(comment, packet) < 0) return null;
        for (int headers = 1; headers < 3; ) {
            if (sync.pageout(page) != 1) return null;
            if (page.serialno() != serial || stream.pagein(page) < 0) return null;
            while (headers < 3) {
                int result = stream.packetout(packet);
                if (result == 0) break;
                if (result < 0 || info.synthesis_headerin(comment, packet) < 0) return null;
                headers++;
            }
        }
        if (info.channels < 1 || info.channels > 8 || info.rate <= 0) return null;

        dsp.synthesis_init(info);
        block.init(dsp);
        float[][][] window = new float[1][][];
        int[] index = new int[info.channels];
        List<float[][]> chunks = new ArrayList<>();
        long samples = 0;
        boolean ended = false;
        while (true) {
            int paged = sync.pageout(page);
            if (paged == 0) break;
            // A hole in the data, a second stream, or audio after the end: not something to re-encode.
            if (paged < 0 || ended || page.serialno() != serial || stream.pagein(page) < 0) return null;
            while (true) {
                int result = stream.packetout(packet);
                if (result == 0) break;
                if (result < 0) return null;
                if (block.synthesis(packet) != 0) return null;
                dsp.synthesis_blockin(block);
                int available;
                while ((available = dsp.synthesis_pcmout(window, index)) > 0) {
                    float[][] chunk = new float[info.channels][available];
                    for (int channel = 0; channel < info.channels; channel++)
                        System.arraycopy(window[0][channel], index[channel], chunk[channel], 0, available);
                    chunks.add(chunk);
                    samples += available;
                    if (samples > Integer.MAX_VALUE - 8 || samples > maxSamples / info.channels) return null;
                    dsp.synthesis_read(available);
                }
            }
            if (page.eos() != 0) ended = true;
        }
        if (!ended || samples == 0) return null;

        float[][] pcm = new float[info.channels][(int) samples];
        int written = 0;
        for (float[][] chunk : chunks) {
            for (int channel = 0; channel < info.channels; channel++)
                System.arraycopy(chunk[channel], 0, pcm[channel], written, chunk[channel].length);
            written += chunk[0].length;
        }
        List<String> comments = new ArrayList<>();
        for (int i = 0; i < comment.comments; i++) {
            byte[] raw = comment.user_comments[i];
            if (raw == null) continue;
            // JOrbis keeps a trailing zero byte in each comment.
            int length = Math.min(comment.comment_lengths[i], raw.length);
            comments.add(new String(raw, 0, length, StandardCharsets.UTF_8));
        }
        return new Audio(info.channels, info.rate, (int) samples, pcm, comments);
    }

    private static byte[] encode(Audio audio) {
        vorbis_info info = new vorbis_info();
        if (!new vorbisenc().vorbis_encode_init_vbr(info, audio.channels(), audio.sampleRate(), QUALITY)) return null;
        vorbis_comment comment = new vorbis_comment();
        for (String tag : audio.comments()) comment.vorbis_comment_add(tag);
        vorbis_dsp_state dsp = new vorbis_dsp_state();
        if (!dsp.vorbis_analysis_init(info)) return null;
        vorbis_block block = new vorbis_block(dsp);
        // A fixed serial number: the same track must always give the same bytes.
        ogg_stream_state stream = new ogg_stream_state(0x5253504D);
        ogg_packet header = new ogg_packet();
        ogg_packet headerComment = new ogg_packet();
        ogg_packet headerCode = new ogg_packet();
        dsp.vorbis_analysis_headerout(comment, header, headerComment, headerCode);
        stream.ogg_stream_packetin(header);
        stream.ogg_stream_packetin(headerComment);
        stream.ogg_stream_packetin(headerCode);

        ByteArrayOutputStream out = new ByteArrayOutputStream(audio.samples() / 8);
        ogg_page page = new ogg_page();
        ogg_packet packet = new ogg_packet();
        while (stream.ogg_stream_flush(page)) write(out, page);

        int position = 0;
        boolean ended = false;
        while (!ended) {
            int count = Math.min(ENCODER_BLOCK, audio.samples() - position);
            if (count == 0) {
                dsp.vorbis_analysis_wrote(0);
            } else {
                float[][] buffer = dsp.vorbis_analysis_buffer(ENCODER_BLOCK);
                for (int channel = 0; channel < audio.channels(); channel++)
                    System.arraycopy(audio.pcm()[channel], position, buffer[channel], dsp.pcm_current, count);
                dsp.vorbis_analysis_wrote(count);
                position += count;
            }
            while (block.vorbis_analysis_blockout(dsp)) {
                block.vorbis_analysis(null);
                block.vorbis_bitrate_addblock();
                while (dsp.vorbis_bitrate_flushpacket(packet)) {
                    stream.ogg_stream_packetin(packet);
                    while (!ended && stream.ogg_stream_pageout(page)) {
                        write(out, page);
                        if (page.ogg_page_eos() > 0) ended = true;
                    }
                }
            }
            // The end of the input must close the stream; if it does not, there is no valid result.
            if (count == 0 && !ended) return null;
        }
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, ogg_page page) {
        out.write(page.header, 0, page.header_len);
        out.write(page.body, 0, page.body_len);
    }
}
