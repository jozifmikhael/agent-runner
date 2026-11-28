import worker


def test_lease_length_seconds_is_the_servers_own_expiry_minus_claim_time() -> None:
    run = {
        "claimedAt": "2026-11-28T15:56:00.100Z",
        "leaseExpiresAt": "2026-11-28T15:56:10.100250Z",
    }

    assert worker.lease_length_seconds(run) == 10.00025
