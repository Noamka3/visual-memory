package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.VideoHeaders.CRC32_ID;
import static dev.visualmemory.video.application.VideoHeaders.DOC_TYPE_ID;
import static dev.visualmemory.video.application.VideoHeaders.EBML_HEADER_ID;
import static dev.visualmemory.video.application.VideoHeaders.EBML_VERSION_ID;
import static dev.visualmemory.video.application.VideoHeaders.REAL_M4A;
import static dev.visualmemory.video.application.VideoHeaders.REAL_MKV;
import static dev.visualmemory.video.application.VideoHeaders.REAL_MOV;
import static dev.visualmemory.video.application.VideoHeaders.REAL_MP4;
import static dev.visualmemory.video.application.VideoHeaders.REAL_WEBM;
import static dev.visualmemory.video.application.VideoHeaders.VOID_ID;
import static dev.visualmemory.video.application.VideoHeaders.concat;
import static dev.visualmemory.video.application.VideoHeaders.docType;
import static dev.visualmemory.video.application.VideoHeaders.ebmlHeader;
import static dev.visualmemory.video.application.VideoHeaders.element;
import static dev.visualmemory.video.application.VideoHeaders.elementWithSize;
import static dev.visualmemory.video.application.VideoHeaders.ftyp;
import static dev.visualmemory.video.application.VideoHeaders.hex;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.domain.VideoFormat;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VideoFormatDetectorTest {

    private static final byte[] WEBM_BODY_START = hex("18538067"); // Segment ID after the header

    @Nested
    class Mp4 {

        @Test
        void recognizesARealMp4Header() {
            assertThat(detect(concat(REAL_MP4, hex("0000000866726565")))).contains(VideoFormat.MP4);
        }

        @ParameterizedTest
        @ValueSource(strings = {"isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "dash"})
        void recognizesEveryAcceptedMajorBrand(String brand) {
            assertThat(detect(ftyp(brand, "isom"))).contains(VideoFormat.MP4);
        }

        @Test
        void acceptsABoxWithoutCompatibleBrands() {
            assertThat(detect(ftyp("mp42"))).contains(VideoFormat.MP4);
        }

        @ParameterizedTest
        @ValueSource(strings = {"qt  ", "M4A ", "M4V ", "heic", "mif1", "avif", "3gp4", "3gp5", "iso3", "ISOM", "MP42"})
        void rejectsOtherMajorBrands(String brand) {
            assertThat(detect(ftyp(brand, "isom", "mp42"))).isEmpty();
        }

        @Test
        void rejectsRealQuickTimeAndAudioOnlyFiles() {
            assertThat(detect(REAL_MOV)).isEmpty();
            assertThat(detect(REAL_M4A)).as("M4A lists isom as a compatible brand").isEmpty();
        }

        @ParameterizedTest
        @ValueSource(longs = {0, 1, 8, 12, 15, 17, 18, 19, 21})
        void rejectsAnInvalidBoxSize(long sizeField) {
            assertThat(detect(concat(ftyp(sizeField, "isom", "isom", "mp41"), new byte[64]))).isEmpty();
        }

        /**
         * A size of 2^31 or more is far beyond any prefix. Reading it as signed would reject it too
         * (as a negative size), so no input can tell the two apart; the code reads it unsigned.
         */
        @ParameterizedTest
        @ValueSource(longs = {0x80000010L, 0xFFFFFFF0L, 0xFFFFFFFFL})
        void rejectsAHugeBoxSize(long sizeField) {
            assertThat(detect(concat(ftyp(sizeField, "isom"), new byte[64]))).isEmpty();
        }

        @Test
        void requiresTheWholeBoxInsideThePrefix() {
            byte[] box = ftyp("isom", "iso2", "mp41");

            assertThat(detect(box)).contains(VideoFormat.MP4);
            assertThat(detect(Arrays.copyOf(box, box.length - 1))).isEmpty();
        }

        @Test
        void requiresFtypAsTheFirstBox() {
            // A 16-byte free box whose data starts with a video brand: only its type is wrong.
            byte[] freeBoxFirst = concat(hex("00000010" + "66726565" + "69736f6d" + "00000000"), REAL_MP4);

            assertThat(detect(freeBoxFirst)).isEmpty();
        }

        @Test
        void rejectsAnotherBoxTypeWithAVideoBrand() {
            byte[] notFtyp = REAL_MP4.clone();
            System.arraycopy("styp".getBytes(US_ASCII), 0, notFtyp, 4, 4);

            assertThat(detect(notFtyp)).isEmpty();
        }
    }

    @Nested
    class Webm {

        @Test
        void recognizesARealWebmHeader() {
            assertThat(detect(concat(REAL_WEBM, WEBM_BODY_START))).contains(VideoFormat.WEBM);
        }

        @Test
        void rejectsRealMatroska() {
            assertThat(detect(concat(REAL_MKV, WEBM_BODY_START))).isEmpty();
        }

        @Test
        void acceptsTrailingNullsAfterTheDocType() {
            assertThat(detect(ebmlHeader(docType("webm\0\0")))).contains(VideoFormat.WEBM);
        }

        @ParameterizedTest
        @ValueSource(strings = {"WebM", "WEBM", "webmx", "web", "\0webm", "webm\0x", " webm", "matroska", ""})
        void requiresTheDocTypeToBeExactlyWebm(String value) {
            assertThat(detect(ebmlHeader(docType(value)))).isEmpty();
        }

        @Test
        void requiresADocType() {
            assertThat(detect(ebmlHeader(element(EBML_VERSION_ID, new byte[] {1})))).isEmpty();
        }

        @Test
        void rejectsTwoDocTypes() {
            assertThat(detect(ebmlHeader(docType("webm"), docType("webm")))).isEmpty();
        }

        @Test
        void skipsCrcAndVoidElements() {
            byte[] header = ebmlHeader(element(CRC32_ID, new byte[4]), element(VOID_ID, new byte[10]), docType("webm"));

            assertThat(detect(header)).contains(VideoFormat.WEBM);
        }

        @Test
        void acceptsMultiByteSizeEncodings() {
            byte[] docTypeWithEightByteSize = elementWithSize(DOC_TYPE_ID, hex("0100000000000004"), "webm".getBytes(US_ASCII));
            byte[] header = elementWithSize(EBML_HEADER_ID, hex("400e"), docTypeWithEightByteSize); // 2-byte size: 14

            assertThat(detect(header)).contains(VideoFormat.WEBM);
        }

        @Test
        void rejectsAnUnknownHeaderSize() {
            // Exactly 127 bytes, the value ff would have if it were not the marker for "unknown size".
            byte[] children = concat(element(VOID_ID, new byte[118]), docType("webm"));

            assertThat(children).hasSize(127);
            assertThat(detect(elementWithSize(EBML_HEADER_ID, hex("407f"), children))).contains(VideoFormat.WEBM);
            assertThat(detect(elementWithSize(EBML_HEADER_ID, hex("ff"), children))).isEmpty();
        }

        @Test
        void rejectsAnUnknownChildSize() {
            byte[] voidData = new byte[127]; // the value ff would have if it were not "unknown size"
            byte[] knownSize = concat(elementWithSize(VOID_ID, hex("407f"), voidData), docType("webm"));
            byte[] unknownSize = concat(elementWithSize(VOID_ID, hex("ff"), voidData), docType("webm"));

            // The header sizes, 137 and 136, differ by one: the size field 407f is one byte longer than ff.
            assertThat(detect(elementWithSize(EBML_HEADER_ID, hex("4089"), knownSize))).contains(VideoFormat.WEBM);
            assertThat(detect(elementWithSize(EBML_HEADER_ID, hex("4088"), unknownSize))).isEmpty();
        }

        @Test
        void rejectsAChildThatEndsOutsideTheHeader() {
            byte[] child = elementWithSize(DOC_TYPE_ID, hex("85"), "webm".getBytes(US_ASCII)); // claims 5 bytes
            byte[] header = concat(elementWithSize(EBML_HEADER_ID, hex("87"), child), new byte[8]);

            assertThat(detect(header)).isEmpty();
        }

        @Test
        void rejectsAHeaderLargerThanThePrefix() {
            byte[] header = ebmlHeader(docType("webm"));

            assertThat(detect(Arrays.copyOf(header, header.length - 1))).isEmpty();
        }

        @Test
        void rejectsAHeaderThatDoesNotFitInThePrefixSize() {
            byte[] bigVoid = elementWithSize(VOID_ID, hex("5000"), new byte[0x1000]); // 2-byte size: 4096
            byte[] header = elementWithSize(EBML_HEADER_ID, hex("500a"), concat(bigVoid, docType("webm"))); // 4106

            assertThat(detect(header)).as("valid when complete").contains(VideoFormat.WEBM);
            assertThat(header.length).isGreaterThan(VideoUploadValidator.PREFIX_BYTES);
            assertThat(detect(Arrays.copyOf(header, VideoUploadValidator.PREFIX_BYTES))).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"00", "0800000000"})
        void requiresTheEbmlHeaderAtTheStart(String leadingBytes) {
            assertThat(detect(concat(hex(leadingBytes), REAL_WEBM))).isEmpty();
        }

        @Test
        void rejectsASizeLongerThanEightBytes() {
            // A 9-byte size field holding the true data size, 31: only its length is invalid.
            byte[] header = concat(hex("1a45dfa3" + "00" + "000000000000001f"), Arrays.copyOfRange(REAL_WEBM, 5, 36));

            assertThat(detect(header)).isEmpty();
        }

        @Test
        void rejectsADifferentFirstElement() {
            byte[] segmentInsteadOfHeader = REAL_WEBM.clone();
            System.arraycopy(hex("18538067"), 0, segmentInsteadOfHeader, 0, 4); // the Segment ID

            assertThat(detect(segmentInsteadOfHeader)).isEmpty();
        }

        @Test
        void rejectsAWellFormedElementWithAnotherIdEvenIfItHoldsAWebmDocType() {
            byte[] segmentInsteadOfHeader = element(0x18538067L, docType("webm"));

            assertThat(detect(segmentInsteadOfHeader)).isEmpty();
        }

        @Test
        void rejectsAChildIdLongerThanFourBytesInsideTheHeader() {
            byte[] fiveByteId = hex("0800000001" + "80"); // a 5-byte ID with empty data

            assertThat(detect(ebmlHeader(docType("webm")))).contains(VideoFormat.WEBM);
            assertThat(detect(ebmlHeader(fiveByteId, docType("webm")))).isEmpty();
        }
    }

    @Nested
    class OtherContent {

        @ParameterizedTest
        @ValueSource(strings = {
            "89504e470d0a1a0a0000000d49484452", // PNG
            "504b03041400000008000000",         // ZIP
            "3c21444f43545950452068746d6c3e",   // <!DOCTYPE html>
            "ffd8ffe000104a464946",             // JPEG
            "000001ba4400040004010189c3f8",     // MPEG program stream
            "52494646240000004156492020"        // RIFF AVI
        })
        void rejectsOtherFileTypes(String header) {
            assertThat(detect(concat(hex(header), new byte[64]))).isEmpty();
        }

        @Test
        void rejectsAnEmptyPrefix() {
            assertThat(detect(new byte[0])).isEmpty();
        }

        @Test
        void requiresAPrefix() {
            assertThatThrownBy(() -> VideoFormatDetector.detect(null)).isInstanceOf(NullPointerException.class);
        }
    }

    @Nested
    class Robustness {

        private static final int[] INTERESTING_BYTES = {0x00, 0x01, 0x07, 0x08, 0x10, 0x3F, 0x40, 0x7F, 0x80, 0x81, 0xFE, 0xFF};

        @Test
        void everyTruncationOfAValidHeaderIsRejectedWithoutFailing() {
            for (byte[] valid : new byte[][] {REAL_MP4, REAL_WEBM, ftyp("mp42")}) {
                for (int length = 0; length < valid.length; length++) {
                    byte[] truncated = Arrays.copyOf(valid, length);
                    assertThat(detect(truncated)).as("length %d", length).isEmpty();
                }
            }
        }

        @Test
        void corruptingAnySingleByteOfAValidHeaderNeverThrows() {
            for (byte[] valid : new byte[][] {REAL_MP4, REAL_WEBM, REAL_MKV, REAL_M4A}) {
                for (int position = 0; position < valid.length; position++) {
                    for (int value : INTERESTING_BYTES) {
                        byte[] corrupted = valid.clone();
                        corrupted[position] = (byte) value;
                        assertThatCode(() -> VideoFormatDetector.detect(corrupted)).doesNotThrowAnyException();
                    }
                }
            }
        }

        @Test
        void corruptedSizeFieldsAreRejected() {
            for (int value : INTERESTING_BYTES) {
                byte[] mp4 = REAL_MP4.clone();
                mp4[3] = (byte) value; // the low byte of the box size
                boolean validBoxSize = value == 0x20 || value == 0x10; // 16 = a box without compatible brands
                assertThat(detect(mp4)).as("mp4 size byte %02x", value)
                        .isEqualTo(validBoxSize ? Optional.of(VideoFormat.MP4) : Optional.empty());

                byte[] webm = REAL_WEBM.clone();
                webm[4] = (byte) value; // the header's 1-byte size field
                assertThat(detect(webm)).as("webm header size byte %02x", value)
                        .isEqualTo(value == 0x9F ? Optional.of(VideoFormat.WEBM) : Optional.empty());

                byte[] docTypeSize = REAL_WEBM.clone();
                docTypeSize[23] = (byte) value; // the DocType's size field
                assertThat(detect(docTypeSize)).as("webm DocType size byte %02x", value)
                        .isEqualTo(value == 0x84 ? Optional.of(VideoFormat.WEBM) : Optional.empty());
            }
        }

        @Test
        void corruptingTheBoxTypeTheBrandOrTheDocTypeIsRejected() {
            int[] mp4Positions = {4, 5, 6, 7, 8, 9, 10, 11}; // "ftyp" and the major brand
            int[] webmPositions = {24, 25, 26, 27};           // the DocType value; "web\0" leaves "web"
            for (int value : INTERESTING_BYTES) {
                for (int position : mp4Positions) {
                    byte[] mp4 = REAL_MP4.clone();
                    mp4[position] = (byte) value;
                    assertThat(detect(mp4)).as("mp4 byte %d = %02x", position, value).isEmpty();
                }
                for (int position : webmPositions) {
                    byte[] webm = REAL_WEBM.clone();
                    webm[position] = (byte) value;
                    assertThat(detect(webm)).as("webm byte %d = %02x", position, value).isEmpty();
                }
            }
        }

        @Test
        void randomMutationsOfValidHeadersNeverThrow() {
            Random random = new Random(20261222L);
            for (byte[] valid : new byte[][] {REAL_MP4, REAL_WEBM}) {
                for (int run = 0; run < 5_000; run++) {
                    byte[] mutated = Arrays.copyOf(valid, valid.length - 8 + random.nextInt(17));
                    for (int flips = 1 + random.nextInt(4); flips > 0; flips--) {
                        mutated[random.nextInt(mutated.length)] = (byte) random.nextInt(256);
                    }
                    assertThatCode(() -> VideoFormatDetector.detect(mutated)).doesNotThrowAnyException();
                }
            }
        }

        @Test
        void randomBytesAreNotRecognized() {
            Random random = new Random(42L);
            for (int run = 0; run < 10_000; run++) {
                byte[] bytes = new byte[random.nextInt(200)];
                random.nextBytes(bytes);
                assertThat(detect(bytes)).isEmpty();
            }
        }
    }

    private static Optional<VideoFormat> detect(byte[] prefix) {
        return VideoFormatDetector.detect(prefix);
    }
}
