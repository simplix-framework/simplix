package dev.simplecore.simplix.file.infrastructure.image.impl;

import lombok.RequiredArgsConstructor;

import javax.imageio.stream.ImageInputStream;
import java.awt.geom.AffineTransform;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * How the stored pixels of a photo are turned to show it the way it was taken: the EXIF tag {@code Orientation}.
 * <p>
 * A phone stores a photo taken upright as the sensor read it, lying on its side, and notes the turn in this tag. ImageIO
 * decodes the pixels as they are stored and drops the tag when it writes them again, so whoever writes the pixels anew
 * turns them first. The constants stand in the order of the tag's values, 1 to 8, and each holds the transform from a
 * stored pixel to the place it is shown at.
 */
@RequiredArgsConstructor
enum ImageOrientation {

    NORMAL(false, 1, 0, 0, 1, 0, 0),
    MIRRORED(false, -1, 0, 0, 1, 1, 0),
    TURNED_180(false, -1, 0, 0, -1, 1, 1),
    MIRRORED_TURNED_180(false, 1, 0, 0, -1, 0, 1),
    MIRRORED_TURNED_270(true, 0, 1, 1, 0, 0, 0),
    TURNED_90(true, 0, 1, -1, 0, 1, 0),
    MIRRORED_TURNED_90(true, 0, -1, -1, 0, 1, 1),
    TURNED_270(true, 0, -1, 1, 0, 0, 1);

    private static final int MARKER = 0xFF;
    private static final int START_OF_IMAGE = 0xD8;
    private static final int END_OF_IMAGE = 0xD9;
    private static final int START_OF_SCAN = 0xDA;
    private static final int APP1 = 0xE1;
    private static final byte[] EXIF_HEADER = {'E', 'x', 'i', 'f', 0, 0};
    private static final int TIFF_MAGIC = 42;
    private static final int TIFF_HEADER_LENGTH = 8;
    private static final int ENTRY_LENGTH = 12;
    private static final int ORIENTATION_TAG = 0x0112;
    private static final int TYPE_SHORT = 3;

    /** Whether the picture shown is as wide as the stored one is high. */
    private final boolean swapsSides;
    /** The transform over a picture whose sides are 1: x and y of the place shown, by x, by y and shifted. */
    private final double xByX;
    private final double yByX;
    private final double xByY;
    private final double yByY;
    private final double xShift;
    private final double yShift;

    /**
     * Reads the orientation of an image and leaves the stream where it stood. An image that is no JPEG, one without
     * the tag and one whose EXIF cannot be read are shown as they are stored.
     *
     * @param input the image, at its first byte
     * @return the orientation, {@link #NORMAL} where the image states none
     * @throws IOException if the stream cannot be read
     */
    static ImageOrientation read(ImageInputStream input) throws IOException {
        long start = input.getStreamPosition();
        try {
            int value = exifOrientation(input);
            return value >= 1 && value <= values().length ? values()[value - 1] : NORMAL;
        } catch (EOFException e) {
            return NORMAL;
        } finally {
            input.seek(start);
        }
    }

    /** The width the picture is shown at, for a stored picture of these sides. */
    int shownWidth(int storedWidth, int storedHeight) {
        return swapsSides ? storedHeight : storedWidth;
    }

    /** The height the picture is shown at, for a stored picture of these sides. */
    int shownHeight(int storedWidth, int storedHeight) {
        return swapsSides ? storedWidth : storedHeight;
    }

    /**
     * The transform that draws the stored picture upright onto a canvas of the given size.
     *
     * @param storedWidth  the width of the stored picture
     * @param storedHeight the height of the stored picture
     * @param canvasWidth  the width of the canvas, which the picture fills
     * @param canvasHeight the height of the canvas, which the picture fills
     * @return the transform from a stored pixel to its place on the canvas
     */
    AffineTransform onto(int storedWidth, int storedHeight, int canvasWidth, int canvasHeight) {
        AffineTransform transform = AffineTransform.getScaleInstance(canvasWidth, canvasHeight);
        transform.concatenate(new AffineTransform(xByX, yByX, xByY, yByY, xShift, yShift));
        transform.scale(1.0 / storedWidth, 1.0 / storedHeight);
        return transform;
    }

    /** The value of the tag in the first EXIF segment that holds it, 0 where none does. */
    private static int exifOrientation(ImageInputStream input) throws IOException {
        if (input.read() != MARKER || input.read() != START_OF_IMAGE) {
            return 0;
        }
        while (input.read() == MARKER) {
            int marker = input.read();
            while (marker == MARKER) {
                marker = input.read();
            }
            if (marker < 0 || marker == START_OF_SCAN || marker == END_OF_IMAGE) {
                return 0;
            }
            int length = input.readUnsignedShort() - 2;
            if (length < 0) {
                return 0;
            }
            if (marker != APP1) {
                input.seek(input.getStreamPosition() + length);
                continue;
            }
            byte[] segment = new byte[length];
            input.readFully(segment);
            int value = orientationIn(segment);
            if (value > 0) {
                return value;
            }
        }
        return 0;
    }

    private static int orientationIn(byte[] segment) {
        int length = segment.length - EXIF_HEADER.length;
        if (length < TIFF_HEADER_LENGTH || !startsWithExifHeader(segment)) {
            return 0;
        }
        ByteBuffer tiff = ByteBuffer.wrap(segment, EXIF_HEADER.length, length).slice();
        tiff.order(tiff.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        long directory = Integer.toUnsignedLong(tiff.getInt(4));
        if (tiff.getShort(2) != TIFF_MAGIC || directory + 2 > length) {
            return 0;
        }
        int first = (int) directory + 2;
        int entries = Short.toUnsignedInt(tiff.getShort((int) directory));
        for (int at = first; at + ENTRY_LENGTH <= length && at < first + entries * ENTRY_LENGTH; at += ENTRY_LENGTH) {
            if (Short.toUnsignedInt(tiff.getShort(at)) == ORIENTATION_TAG && tiff.getShort(at + 2) == TYPE_SHORT) {
                return Short.toUnsignedInt(tiff.getShort(at + 8));
            }
        }
        return 0;
    }

    private static boolean startsWithExifHeader(byte[] segment) {
        for (int i = 0; i < EXIF_HEADER.length; i++) {
            if (segment[i] != EXIF_HEADER[i]) {
                return false;
            }
        }
        return true;
    }
}
