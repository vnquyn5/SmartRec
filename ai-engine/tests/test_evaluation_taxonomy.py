from benchmarks.evaluation_taxonomy import ErrorObservation, classify_runner_failure


def test_taxonomy_does_not_promote_symptoms_to_verified_root_cause():
    observed = classify_runner_failure("SYN-001", "INVALID_JSON")
    assert observed.category == "INVALID_JSON_OR_SCHEMA"
    assert observed.to_dict()["cause_status"] == "OBSERVED"

    suspected = ErrorObservation(
        sample_id="SYN-001",
        category="CODE_SWITCHING_OR_GLOSSARY",
        observed_symptom="Recognized term differs from reference.",
        suspected_cause="Code switching",
    )
    assert suspected.to_dict()["cause_status"] == "SUSPECTED"
    assert suspected.to_dict()["verified_cause"] is None

    verified = ErrorObservation(
        sample_id="SYN-001",
        category="OCR_RECOGNITION",
        observed_symptom="One character differs from an approved OCR reference.",
        verified_cause="Low contrast in the source frame",
        verification_method="Reviewer compared the frame and approved reference.",
    )
    assert verified.to_dict()["cause_status"] == "VERIFIED"
