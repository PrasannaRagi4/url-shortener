# Core URL shortening service

## Requirement

Build a URL shortener with core APIs, analytics and reliability features.

## Assumptions

- Click counts are informational, not billed; minutes-fresh analytics are acceptable
- Codes are 7-character base62 from a CSPRNG; uniqueness is enforced by the database
- Single region, single writer; the service runs behind a proxy that overwrites `X-Forwarded-For`

## Acceptance criteria

- `POST /links` creates a short link and returns 201 with the code and short URL
- A custom alias is accepted if free and returns 409 `alias_taken` otherwise
- Replaying a create with the same `Idempotency-Key` returns the original link with 200
- `GET /{code}` responds 302 with `Cache-Control: no-store`; 404 for an unknown code, 410 for an expired or retired one
- Clicks are recorded off the redirect path and served from `GET /links/{code}/stats` as daily counts and top referrers
- URLs resolving to private, loopback or link-local addresses are rejected with 400 `invalid_url`
- Redirects and creates are rate limited per client IP; the limiter fails open if Redis is unavailable

## Out of scope

- User accounts and link ownership
- Multi-region deployment
