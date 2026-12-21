package com.example.smartrec.service;

import java.time.Instant;

/** Pure eligibility evaluation. It never performs storage or database operations. */
public final class PurgeEligibilityEvaluator {
    private PurgeEligibilityEvaluator() {
    }

    public enum Status {
        ELIGIBLE,
        NOT_ELIGIBLE,
        PROTECTED,
        UNKNOWN
    }

    /** CLEAR means an explicit negative/clear result; UNKNOWN must not be treated as CLEAR. */
    public enum ProtectionState {
        CLEAR,
        PROTECTED,
        UNKNOWN
    }

    public enum Reason {
        ELIGIBLE,
        NOT_IN_TRASH,
        RETENTION_UNKNOWN,
        RETENTION_NOT_EXPIRED,
        LEGAL_HOLD_ACTIVE,
        ACTIVE_JOB,
        SHARED_OBJECT_REFERENCE,
        LEGAL_HOLD_UNKNOWN,
        ACTIVE_JOB_UNKNOWN,
        OBJECT_REFERENCES_UNKNOWN
    }

    public record Evaluation(Status status, Reason reason) {
    }

    public static Evaluation evaluate(
            Instant now,
            boolean inTrash,
            Instant purgeAt,
            ProtectionState legalHold,
            ProtectionState activeJob,
            ProtectionState sharedObjectReference) {
        if (!inTrash) {
            return new Evaluation(Status.NOT_ELIGIBLE, Reason.NOT_IN_TRASH);
        }
        if (now == null || purgeAt == null) {
            return new Evaluation(Status.UNKNOWN, Reason.RETENTION_UNKNOWN);
        }
        if (now.isBefore(purgeAt)) {
            return new Evaluation(Status.NOT_ELIGIBLE, Reason.RETENTION_NOT_EXPIRED);
        }
        if (legalHold == ProtectionState.PROTECTED) {
            return new Evaluation(Status.PROTECTED, Reason.LEGAL_HOLD_ACTIVE);
        }
        if (activeJob == ProtectionState.PROTECTED) {
            return new Evaluation(Status.PROTECTED, Reason.ACTIVE_JOB);
        }
        if (sharedObjectReference == ProtectionState.PROTECTED) {
            return new Evaluation(Status.PROTECTED, Reason.SHARED_OBJECT_REFERENCE);
        }
        if (legalHold != ProtectionState.CLEAR) {
            return new Evaluation(Status.UNKNOWN, Reason.LEGAL_HOLD_UNKNOWN);
        }
        if (activeJob != ProtectionState.CLEAR) {
            return new Evaluation(Status.UNKNOWN, Reason.ACTIVE_JOB_UNKNOWN);
        }
        if (sharedObjectReference != ProtectionState.CLEAR) {
            return new Evaluation(Status.UNKNOWN, Reason.OBJECT_REFERENCES_UNKNOWN);
        }
        return new Evaluation(Status.ELIGIBLE, Reason.ELIGIBLE);
    }
}
