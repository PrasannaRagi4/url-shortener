# Link ownership for a live service

## Requirement

Anyone can currently read any link's statistics and delete any link. Add ownership so a link
can only be administered by whoever created it.

## Assumptions

- Ownership is held by an API key, not a user account
- Existing unowned links are grandfathered until a backfill completes
- Redirects remain public: ownership governs administration only

## Acceptance criteria

- A link created with an `X-API-Key` header is owned by that key, stored in a new nullable `owner_key_id` column on the link table
- For an owned link, stats and delete return 403 `forbidden` for a different key and 401 `unauthenticated` without a key
- Unowned links remain administrable while `AUTH_MODE` is OPTIONAL and are refused when it is REQUIRED
- An idempotent replay never returns a link owned by another key; it returns 409 `idempotency_key_conflict`
- Redirects are never authenticated and perform no credential lookup

## Out of scope

- User accounts, key scopes and key expiry
- Backfill tooling for `owner_key_id`
