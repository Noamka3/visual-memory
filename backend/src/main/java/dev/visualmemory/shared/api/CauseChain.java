package dev.visualmemory.shared.api;

import java.util.ArrayList;
import java.util.List;

/** An exception and its causes, outermost first. */
final class CauseChain {

    private CauseChain() {
    }

    /** At most {@code maxDepth} of them, so a cause cycle cannot loop. */
    static List<Throwable> of(Throwable failure, int maxDepth) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable current = failure; current != null && chain.size() < maxDepth; current = current.getCause()) {
            chain.add(current);
        }
        return chain;
    }
}
