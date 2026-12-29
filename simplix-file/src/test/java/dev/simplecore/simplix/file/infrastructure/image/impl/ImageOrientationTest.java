package dev.simplecore.simplix.file.infrastructure.image.impl;

import dev.simplecore.simplix.file.config.ImageProperties;
import dev.simplecore.simplix.file.infrastructure.image.ImageMetadata;
import dev.simplecore.simplix.file.infrastructure.image.ProcessedImage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A photo is measured and written the way it is shown, whatever turn its EXIF orientation asks for. */
@DisplayName("AwtImageProcessingService and the EXIF orientation")
class ImageOrientationTest {

    /** The picture as it is shown: portrait, a colour in each corner. */
    private static final int WIDTH = 240;
    private static final int HEIGHT = 360;
    private static final Color TOP_LEFT = Color.RED;
    private static final Color TOP_RIGHT = Color.GREEN;
    private static final Color BOTTOM_LEFT = Color.BLUE;
    private static final Color BOTTOM_RIGHT = Color.YELLOW;

    private AwtImageProcessingService service;

    @BeforeEach
    void setUp() {
        service = new AwtImageProcessingService(new ImageProperties());
    }

    @ParameterizedTest(name = "orientation {0}")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    @DisplayName("a photo over the limit is resized upright, to the limit of the sides shown")
    void resizedUpright(int orientation) throws IOException {
        ProcessedImage result = service.resizeIfExceeds(photo(orientation), 1000, 180);

        assertThat(result.width()).isEqualTo(120);
        assertThat(result.height()).isEqualTo(180);
        assertUpright(result);
    }

    @ParameterizedTest(name = "orientation {0}")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    @DisplayName("a thumbnail is upright, and so is an image resized to a size")
    void thumbnailUpright(int orientation) throws IOException {
        ProcessedImage thumbnail = service.generateThumbnail(photo(orientation), 128, 128);
        assertThat(thumbnail.width()).isEqualTo(85);
        assertThat(thumbnail.height()).isEqualTo(128);
        assertUpright(thumbnail);

        ProcessedImage resized = service.resize(photo(orientation), 90, 90, true);
        assertThat(resized.width()).isEqualTo(60);
        assertThat(resized.height()).isEqualTo(90);
        assertUpright(resized);
    }

    @ParameterizedTest(name = "orientation {0}")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    @DisplayName("an image converted to WebP is upright, resized or not")
    void convertedUpright(int orientation) throws IOException {
        assumeTrue(service.isWebpSupported());

        ProcessedImage converted = service.convertToWebp(photo(orientation), 90, false);
        assertThat(converted.width()).isEqualTo(WIDTH);
        assertThat(converted.height()).isEqualTo(HEIGHT);
        assertUpright(converted);

        ProcessedImage within = service.optimizeAndConvertToWebp(photo(orientation), 1000, 1000, 90);
        assertThat(within.width()).isEqualTo(WIDTH);
        assertUpright(within);

        ProcessedImage reduced = service.optimizeAndConvertToWebp(photo(orientation), 1000, 180, 90);
        assertThat(reduced.height()).isEqualTo(180);
        assertUpright(reduced);
    }

    @ParameterizedTest(name = "orientation {0}")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8})
    @DisplayName("the size of a photo is the size shown, and one within the limit is returned as it was sent")
    void measuredAsShown(int orientation) throws IOException {
        ImageMetadata metadata = service.extractMetadata(photo(orientation));
        assertThat(metadata.width()).isEqualTo(WIDTH);
        assertThat(metadata.height()).isEqualTo(HEIGHT);
        assertThat(metadata.isPortrait()).isTrue();

        byte[] sent = jpeg(orientation, ByteOrder.BIG_ENDIAN);
        ProcessedImage kept = service.resizeIfExceeds(new ByteArrayInputStream(sent), WIDTH, HEIGHT);
        assertThat(kept.data()).isEqualTo(sent);
        assertThat(kept.width()).isEqualTo(WIDTH);
        assertThat(kept.height()).isEqualTo(HEIGHT);
    }

    @Test
    @DisplayName("a phone photo taken upright, stored on its side, is reduced without a line of the background at its edges")
    void phonePhotoFillsItsFrame() throws IOException {
        BufferedImage stored = new BufferedImage(403, 302, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < stored.getHeight(); y++) {
            for (int x = 0; x < stored.getWidth(); x++) {
                stored.setRGB(x, y, Color.BLUE.getRGB());
            }
        }

        ProcessedImage result = service.resizeIfExceeds(
                new ByteArrayInputStream(withExif(jpegOf(stored), exif(6, ByteOrder.LITTLE_ENDIAN))), 205, 205);

        assertThat(result.width()).isEqualTo(153);
        assertThat(result.height()).isEqualTo(205);
        BufferedImage shown = decoded(result);
        for (int at = 0; at < shown.getWidth(); at++) {
            assertNear(shown, at, 0, Color.BLUE);
            assertNear(shown, at, shown.getHeight() - 1, Color.BLUE);
        }
        for (int at = 0; at < shown.getHeight(); at++) {
            assertNear(shown, 0, at, Color.BLUE);
            assertNear(shown, shown.getWidth() - 1, at, Color.BLUE);
        }
    }

    @Test
    @DisplayName("the tag is read in either byte order, behind a segment of another kind")
    void eitherByteOrder() throws IOException {
        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            byte[] photo = withExif(withSegment(jpegOf(stored(6)), "http://ns.adobe.com/xap/1.0/\0<x/>".getBytes()),
                    exif(6, order));
            assertThat(service.extractMetadata(new ByteArrayInputStream(photo)).width()).isEqualTo(WIDTH);
            byte[] behind = withSegment(withExif(jpegOf(stored(6)), exif(6, order)),
                    "http://ns.adobe.com/xap/1.0/\0<x/>".getBytes());
            assertThat(service.extractMetadata(new ByteArrayInputStream(behind)).width()).isEqualTo(WIDTH);
        }
    }

    @Test
    @DisplayName("an image whose EXIF is cut off, points nowhere or names no turn is shown as it is stored")
    void unreadableExifChangesNothing() throws IOException {
        byte[] whole = exif(6, ByteOrder.BIG_ENDIAN);
        byte[] pointsNowhere = whole.clone();
        ByteBuffer.wrap(pointsNowhere).putInt(10, 0x7FFFFFF0);
        for (byte[] broken : new byte[][]{Arrays.copyOf(whole, 12), Arrays.copyOf(whole, 20), pointsNowhere,
                exif(0, ByteOrder.BIG_ENDIAN), exif(9, ByteOrder.BIG_ENDIAN), new byte[0]}) {
            ImageMetadata metadata = service.extractMetadata(
                    new ByteArrayInputStream(withExif(jpegOf(stored(6)), broken)));
            assertThat(metadata.width()).isEqualTo(HEIGHT);
            assertThat(metadata.height()).isEqualTo(WIDTH);
        }
    }

    /** The colour of a place of the picture shown. */
    private static Color shownAt(int u, int v) {
        boolean left = u < WIDTH / 2;
        return v < HEIGHT / 2 ? (left ? TOP_LEFT : TOP_RIGHT) : (left ? BOTTOM_LEFT : BOTTOM_RIGHT);
    }

    /**
     * The pixels a camera stores for the picture shown, by the words of the EXIF standard: which side of the picture
     * shown the first stored row stands on, and which the first stored column.
     */
    private static BufferedImage stored(int orientation) {
        String sides = switch (orientation) {
            case 1 -> "top left";
            case 2 -> "top right";
            case 3 -> "bottom right";
            case 4 -> "bottom left";
            case 5 -> "left top";
            case 6 -> "right top";
            case 7 -> "right bottom";
            case 8 -> "left bottom";
            default -> throw new IllegalArgumentException("No orientation " + orientation);
        };
        String firstRow = sides.split(" ")[0];
        String firstColumn = sides.split(" ")[1];
        boolean rowsStandUpright = firstRow.equals("left") || firstRow.equals("right");
        BufferedImage image = new BufferedImage(rowsStandUpright ? HEIGHT : WIDTH, rowsStandUpright ? WIDTH : HEIGHT,
                BufferedImage.TYPE_INT_RGB);
        for (int row = 0; row < image.getHeight(); row++) {
            for (int column = 0; column < image.getWidth(); column++) {
                int u = 0;
                int v = 0;
                switch (firstRow) {
                    case "top" -> v = row;
                    case "bottom" -> v = HEIGHT - 1 - row;
                    case "left" -> u = row;
                    default -> u = WIDTH - 1 - row;
                }
                switch (firstColumn) {
                    case "left" -> u = column;
                    case "right" -> u = WIDTH - 1 - column;
                    case "top" -> v = column;
                    default -> v = HEIGHT - 1 - column;
                }
                image.setRGB(column, row, shownAt(u, v).getRGB());
            }
        }
        return image;
    }

    private static ByteArrayInputStream photo(int orientation) throws IOException {
        return new ByteArrayInputStream(jpeg(orientation, ByteOrder.BIG_ENDIAN));
    }

    private static byte[] jpeg(int orientation, ByteOrder order) throws IOException {
        return withExif(jpegOf(stored(orientation)), exif(orientation, order));
    }

    private static byte[] jpegOf(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    /** An EXIF segment whose first directory holds a string-like entry and the orientation. */
    private static byte[] exif(int orientation, ByteOrder order) {
        ByteBuffer exif = ByteBuffer.allocate(44).order(order);
        exif.put(new byte[]{'E', 'x', 'i', 'f', 0, 0});
        exif.put(order == ByteOrder.LITTLE_ENDIAN ? new byte[]{'I', 'I'} : new byte[]{'M', 'M'});
        exif.putShort((short) 42).putInt(8).putShort((short) 2);
        exif.putShort((short) 0x0100).putShort((short) 4).putInt(1).putInt(4032);
        exif.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        exif.putInt(0);
        return exif.array();
    }

    private static byte[] withExif(byte[] jpeg, byte[] exif) {
        return withSegment(jpeg, exif);
    }

    /** The JPEG with an APP1 segment directly after its first marker. */
    private static byte[] withSegment(byte[] jpeg, byte[] content) {
        return ByteBuffer.allocate(jpeg.length + content.length + 4)
                .put(jpeg, 0, 2)
                .put((byte) 0xFF).put((byte) 0xE1).putShort((short) (content.length + 2)).put(content)
                .put(jpeg, 2, jpeg.length - 2)
                .array();
    }

    private static BufferedImage decoded(ProcessedImage image) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(image.data()));
    }

    private static void assertUpright(ProcessedImage image) throws IOException {
        BufferedImage shown = decoded(image);
        assertThat(shown.getWidth()).isEqualTo(image.width());
        assertThat(shown.getHeight()).isEqualTo(image.height());
        int right = shown.getWidth() - 4;
        int bottom = shown.getHeight() - 4;
        assertNear(shown, 3, 3, TOP_LEFT);
        assertNear(shown, right, 3, TOP_RIGHT);
        assertNear(shown, 3, bottom, BOTTOM_LEFT);
        assertNear(shown, right, bottom, BOTTOM_RIGHT);
    }

    /** Compares with what the compression of a JPEG or a WebP leaves of a full colour. */
    private static void assertNear(BufferedImage image, int x, int y, Color expected) {
        Color actual = new Color(image.getRGB(x, y));
        assertThat(Math.max(Math.abs(actual.getRed() - expected.getRed()),
                Math.max(Math.abs(actual.getGreen() - expected.getGreen()), Math.abs(actual.getBlue() - expected.getBlue()))))
                .as("%s at %d,%d where %s is expected", actual, x, y, expected).isLessThan(60);
    }
}
