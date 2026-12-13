package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.example.smartrec.service.PurgeEligibilityEvaluator.Evaluation;
import com.example.smartrec.service.PurgeEligibilityEvaluator.ProtectionState;
import com.example.smartrec.service.PurgeEligibilityEvaluator.Reason;
import com.example.smartrec.service.PurgeEligibilityEvaluator.Status;

class PurgeEligibilityEvaluatorTest {
    private static final Instant EXPIRY = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void retentionBoundaryIsInclusiveOnlyWhenEveryProtectionIsExplicitlyClear() {
        Evaluation before = evaluate(EXPIRY.minusMillis(1), ProtectionState.CLEAR,
                ProtectionState.CLEAR, ProtectionState.CLEAR);
        Evaluation atBoundary = evaluate(EXPIRY, ProtectionState.CLEAR,
                ProtectionState.CLEAR, ProtectionState.CLEAR);
        Evaluation after = evaluate(EXPIRY.plusMillis(1), ProtectionState.CLEAR,
                ProtectionState.CLEAR, ProtectionState.CLEAR);

        assertEquals(new Evaluation(Status.NOT_ELIGIBLE, Reason.RETENTION_NOT_EXPIRED), before);
        assertEquals(new Evaluation(Status.ELIGIBLE, Reason.ELIGIBLE), atBoundary);
        assertEquals(new Evaluation(Status.ELIGIBLE, Reason.ELIGIBLE), after);
    }

    @Test
    void missingRetentionMetadataIsUnknown() {
        Evaluation result = PurgeEligibilityEvaluator.evaluate(
                EXPIRY, true, null, ProtectionState.CLEAR, ProtectionState.CLEAR, ProtectionState.CLEAR);

        assertEquals(new Evaluation(Status.UNKNOWN, Reason.RETENTION_UNKNOWN), result);
    }

    @Test
    void nonTrashedMediaIsNeverPurgeEligible() {
        Evaluation result = PurgeEligibilityEvaluator.evaluate(
                EXPIRY, false, EXPIRY.minusMillis(1), ProtectionState.CLEAR,
                ProtectionState.CLEAR, ProtectionState.CLEAR);

        assertEquals(new Evaluation(Status.NOT_ELIGIBLE, Reason.NOT_IN_TRASH), result);
    }

    @Test
    void legalHoldActiveOrUnknownFailsClosed() {
        Evaluation active = evaluate(EXPIRY, ProtectionState.PROTECTED,
                ProtectionState.CLEAR, ProtectionState.CLEAR);
        Evaluation unknown = evaluate(EXPIRY, ProtectionState.UNKNOWN,
                ProtectionState.CLEAR, ProtectionState.CLEAR);

        assertEquals(new Evaluation(Status.PROTECTED, Reason.LEGAL_HOLD_ACTIVE), active);
        assertEquals(new Evaluation(Status.UNKNOWN, Reason.LEGAL_HOLD_UNKNOWN), unknown);
    }

    @Test
    void activeJobOrSharedObjectReferenceProtectsTheObject() {
        Evaluation activeJob = evaluate(EXPIRY, ProtectionState.CLEAR,
                ProtectionState.PROTECTED, ProtectionState.CLEAR);
        Evaluation sharedObject = evaluate(EXPIRY, ProtectionState.CLEAR,
                ProtectionState.CLEAR, ProtectionState.PROTECTED);

        assertEquals(new Evaluation(Status.PROTECTED, Reason.ACTIVE_JOB), activeJob);
        assertEquals(new Evaluation(Status.PROTECTED, Reason.SHARED_OBJECT_REFERENCE), sharedObject);
    }

    @Test
    void unknownActiveJobOrReferencesDoesNotBecomeClear() {
        Evaluation activeJob = evaluate(EXPIRY, ProtectionState.CLEAR,
                ProtectionState.UNKNOWN, ProtectionState.CLEAR);
        Evaluation references = evaluate(EXPIRY, ProtectionState.CLEAR,
                ProtectionState.CLEAR, ProtectionState.UNKNOWN);

        assertEquals(new Evaluation(Status.UNKNOWN, Reason.ACTIVE_JOB_UNKNOWN), activeJob);
        assertEquals(new Evaluation(Status.UNKNOWN, Reason.OBJECT_REFERENCES_UNKNOWN), references);
    }

    private Evaluation evaluate(
            Instant now,
            ProtectionState legalHold,
            ProtectionState activeJob,
            ProtectionState sharedReference) {
        return PurgeEligibilityEvaluator.evaluate(
                now, true, EXPIRY, legalHold, activeJob, sharedReference);
    }
}
