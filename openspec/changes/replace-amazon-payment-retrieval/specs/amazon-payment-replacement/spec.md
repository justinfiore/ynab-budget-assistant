# Spec Delta

## Purpose

Define an evidence-gated replacement of Amazon payment acquisition with one authenticated browser method only if the requests-first approach fails the agreed retrieval needs and replacement work receives explicit approval.

## ADDED Requirements

### Requirement: Conditional replacement requires evidence and approval
Replacement work SHALL remain deferred unless authorized instrumented evaluation of capture-amazon-payment-observations fails agreed usable-data or coverage needs and Justin approves activation. Successful requests evaluation SHALL end the contingency without browser implementation. Browser readiness SHALL require demonstrated authenticated payment access and required capture behavior, not a presumed fix for authentication or detection.

#### Scenario: Requests satisfies the agreed needs
- **WHEN** primary evaluation obtains the agreed useful data and coverage
- **THEN** no browser replacement is implemented or selected

#### Scenario: Requests fails but browser authentication is unproven
- **WHEN** requests is inadequate and the isolated replacement trial reaches sign-in rather than payments
- **THEN** production replacement is blocked and neither library failure nor HTTP 200 is treated as browser-readiness proof

### Requirement: Browser payment access is isolated and authenticated
The replacement SHALL use a separately approved owner-only account-bound profile, ordinary Chromium identity and normal resources/JavaScript. It SHALL NOT overwrite order/requests cookies, submit unattended passwords/MFA, solve challenges or infer authentication from cookie presence, expiry or HTTP status. Required browser-runtime failures SHALL be explicit.

#### Scenario: Browser lands on sign-in or challenge
- **WHEN** navigation exposes authentication controls instead of recognized payment access
- **THEN** collection stops without trusted payment success or automatic credential retries

#### Scenario: Recognized payments data loads
- **WHEN** the account-bound context exposes validated payments data or an explicit authenticated empty ledger without sign-in/challenge controls
- **THEN** access may be reported as demonstrated while scope, coverage and financial authority remain separately qualified

#### Scenario: Operator performs isolated trials
- **WHEN** a live replacement trial is explicitly approved
- **THEN** acquisition actions are at least 30 seconds apart, normal resources remain enabled, errors stop iteration and protected production state remains unchanged

### Requirement: Rendered collection preserves coverage and process bounds
The replacement SHALL validate actual transaction JSON or recognized fixture-backed rendered rows under existing deadlines, locks and output bounds. It SHALL harvest virtualized rows before removal, preserve multiplicity/order references and require changed state for continuation. Stalls, missing controls and caps SHALL NOT imply completeness. Existing observation and financial-authority limits SHALL remain in force.

#### Scenario: Next or scrolling yields no trustworthy progress
- **WHEN** continuation stalls or a DOM window exposes no validated new state
- **THEN** the result remains partial or unavailable with a bounded reason instead of claiming exhaustion

#### Scenario: Equal rows and partial observations are captured
- **WHEN** rendered or JSON data contains equal-value occurrences or incomplete coverage
- **THEN** identity uncertainty survives normalization/cache replay and the rows alone cannot authorize new financial writes

#### Scenario: Dry-run or interruption occurs
- **WHEN** dry-run uses a disposable approved-profile copy or the browser process is interrupted
- **THEN** no sign-in or persistent dry-run writes occur and all descendants/temporary state are cleaned up within process bounds
