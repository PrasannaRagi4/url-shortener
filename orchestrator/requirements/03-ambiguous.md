# Link performance visibility

## Requirement

Users should be able to see how their links are performing.

## Assumptions

- "performing" means total clicks per UTC day and top referrer hosts; no unique visitors, geography or device data
- "see" means a JSON API endpoint, not a dashboard or export
- "their" is enforced once ownership exists; until then statistics are readable by anyone holding the code
- Minutes-fresh data is acceptable, and the response states its freshness

## Acceptance criteria

- `GET /links/{code}/stats` returns total clicks, daily click counts for a requested number of days (1-365) and the top N referrer hosts (1-50)
- Referrers are reduced to host only; paths, query strings and tokens are never stored
- The response includes `freshnessSeconds`, the maximum lag of the counts
- Recording a click adds no database write to the redirect path

## Out of scope

- Unique visitors (a privacy decision with legal weight; reversible direction is to not collect)
- Dashboards, CSV export, scheduled reports
