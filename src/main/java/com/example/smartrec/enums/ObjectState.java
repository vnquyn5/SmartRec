package com.example.smartrec.enums;

import java.util.Set;

/** Registry metadata state only; it never performs physical storage operations. */
public enum ObjectState {
    PENDING,
    UPLOADING,
    READY,
    MARKED_FOR_DELETION,
    DELETED;

    public Set<ObjectState> allowedNextStates() {
        return switch (this) {
            case PENDING -> Set.of(UPLOADING, READY, MARKED_FOR_DELETION);
            case UPLOADING -> Set.of(READY, MARKED_FOR_DELETION, PENDING);
            case READY -> Set.of(MARKED_FOR_DELETION, READY);
            case MARKED_FOR_DELETION -> Set.of(READY);
            case DELETED -> Set.of();
        };
    }
}
