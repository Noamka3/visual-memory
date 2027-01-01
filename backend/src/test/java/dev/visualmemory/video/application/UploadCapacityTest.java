package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.application.UploadRefusedException.Reason;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** How many uploads {@link UploadCapacity} lets in, and that every place and every byte comes back. */
class UploadCapacityTest {

    private static final long ENOUGH = 1_000_000;

    private long freeBytes = ENOUGH;

    @Test
    void letsInAsManyAsAllowedAndOneMoreWhenOneLeaves() {
        UploadCapacity capacity = new UploadCapacity(2, 0, () -> freeBytes);
        capacity.enter(1);
        UploadCapacity.Place second = capacity.enter(1);

        assertRefused(capacity, 1, Reason.TOO_MANY_UPLOADS);
        second.close();

        assertThatNoException().isThrownBy(() -> capacity.enter(1));
        assertRefused(capacity, 1, Reason.TOO_MANY_UPLOADS);
    }

    /** Otherwise one more upload than allowed could enter afterwards. */
    @Test
    void closingAPlaceTwiceGivesBackOne() {
        UploadCapacity capacity = new UploadCapacity(1, 0, () -> freeBytes);
        UploadCapacity.Place place = capacity.enter(1);

        place.close();
        place.close();

        capacity.enter(1);
        assertRefused(capacity, 1, Reason.TOO_MANY_UPLOADS);
    }

    @Test
    void anUploadNeedsTwiceItsSizeBeyondTheReserve() {
        UploadCapacity capacity = new UploadCapacity(4, 100, () -> freeBytes);
        freeBytes = 100 + 2 * 50;

        assertRefused(capacity, 51, Reason.NOT_ENOUGH_DISK_SPACE);
        assertThatNoException().isThrownBy(() -> capacity.enter(50));
    }

    @Test
    void spaceThatARunningUploadWillNeedIsNotGivenAway() {
        UploadCapacity capacity = new UploadCapacity(4, 0, () -> 300);
        UploadCapacity.Place first = capacity.enter(100);

        assertRefused(capacity, 51, Reason.NOT_ENOUGH_DISK_SPACE);
        UploadCapacity.Place small = capacity.enter(50);
        small.close();
        first.close();

        assertThatNoException().isThrownBy(() -> capacity.enter(150));
    }

    @Test
    void aRefusedUploadTakesNothing() {
        UploadCapacity capacity = new UploadCapacity(1, 0, () -> freeBytes);
        assertRefused(capacity, ENOUGH, Reason.NOT_ENOUGH_DISK_SPACE);

        assertThatNoException().isThrownBy(() -> capacity.enter(ENOUGH / 2));
    }

    @Test
    void aDiskThatIsFullerThanTheReserveAcceptsNothing() {
        UploadCapacity capacity = new UploadCapacity(4, 100, () -> 40);

        assertRefused(capacity, 0, Reason.NOT_ENOUGH_DISK_SPACE);
    }

    @Test
    void aDiskThatCannotBeAskedTakesNoPlace() {
        VideoStorageException failure = new VideoStorageException("simulated");
        UploadCapacity capacity = new UploadCapacity(1, 0, () -> {
            if (freeBytes == 0) {
                throw failure;
            }
            return freeBytes;
        });
        freeBytes = 0;
        assertThatThrownBy(() -> capacity.enter(1)).isSameAs(failure);
        freeBytes = ENOUGH;

        assertThatNoException().isThrownBy(() -> capacity.enter(1));
    }

    /** Java reports an extremely large disk as Long.MAX_VALUE. */
    @Test
    void hugeNumbersDoNotOverflow() {
        UploadCapacity hugeDisk = new UploadCapacity(3, 0, () -> Long.MAX_VALUE);
        assertThatNoException().isThrownBy(() -> hugeDisk.enter(Long.MAX_VALUE / 2));
        assertRefused(hugeDisk, Long.MAX_VALUE, Reason.NOT_ENOUGH_DISK_SPACE);

        UploadCapacity hugeReserve = new UploadCapacity(3, Long.MAX_VALUE, () -> 0);
        assertRefused(hugeReserve, 1, Reason.NOT_ENOUGH_DISK_SPACE);
        assertRefused(hugeReserve, Long.MAX_VALUE, Reason.NOT_ENOUGH_DISK_SPACE);
    }

    @Test
    void impossibleNumbersAreRejected() {
        assertThatThrownBy(() -> new UploadCapacity(0, 0, () -> 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UploadCapacity(1, -1, () -> 0)).isInstanceOf(IllegalArgumentException.class);
        UploadCapacity capacity = new UploadCapacity(1, 0, () -> freeBytes);
        assertThatThrownBy(() -> capacity.enter(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ofManyAtTheSameTimeExactlyTheAllowedNumberEnters() throws Exception {
        for (int round = 0; round < 200; round++) {
            UploadCapacity byPlaces = new UploadCapacity(4, 0, () -> freeBytes);
            UploadCapacity bySpace = new UploadCapacity(50, 0, () -> 300);

            assertThat(entered(byPlaces, 1)).isEqualTo(4);
            assertThat(entered(bySpace, 50)).isEqualTo(3);
        }
    }

    private static long entered(UploadCapacity capacity, long bytes) throws Exception {
        List<Callable<Boolean>> uploads = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            uploads.add(() -> {
                try {
                    capacity.enter(bytes);
                    return true;
                } catch (UploadRefusedException refused) {
                    return false;
                }
            });
        }
        long entered = 0;
        try (ExecutorService executor = Executors.newFixedThreadPool(uploads.size())) {
            for (Future<Boolean> upload : executor.invokeAll(uploads)) {
                entered += upload.get() ? 1 : 0;
            }
        }
        return entered;
    }

    private static void assertRefused(UploadCapacity capacity, long bytes, Reason reason) {
        assertThatThrownBy(() -> capacity.enter(bytes)).isInstanceOfSatisfying(UploadRefusedException.class,
                refusal -> assertThat(refusal.reason()).isEqualTo(reason));
    }
}
