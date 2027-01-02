# RideX B2C — Backend Architecture

## Architectural style

Package by feature, with layers inside each feature. One folder per module; everything that
module needs lives in it.

- `<feature>/controller/` — REST and STOMP endpoints
- `<feature>/service/` — business logic, and helpers such as `SeatMap` or `FareCalculator`
- `<feature>/repository/` — Spring Data repositories and hand-written SQL
- `<feature>/entity/`, `<feature>/enums/` — JPA entities, statuses and types. **No Spring imports**,
  so state machines test without booting a context
- `<feature>/scheduler/` — `@Scheduled` jobs, where a feature has them
- `<feature>/model/` — plain records that are not entities (`Fare`, `RouteEstimate`)
- `<feature>/dto/` — request and response records for that feature's endpoints
- `platform/` — security, error handling, correlation IDs: cross-cutting, owned by no feature
- `shared/` — primitives used by more than one feature (Money, ULIDs, hashing)

Superseded the earlier `api / application / domain / infrastructure` split, which spread one
feature across four top-level folders and left module boundaries invisible. See ADR-009.

## Suggested modules

auth
user
rider
driver
vehicle
trip
dispatch
pricing
payment
billing
payout
notification
support
promotion
location
admin
media
audit

## Example package shape

```
com.ridex
├── trip/
│   ├── controller/   TripController
│   ├── service/      TripService, TripLocationBroadcaster, TripTopicGuard
│   ├── repository/   TripRepository, TripStatusHistoryRepository
│   ├── entity/       Trip, TripFareLine, TripStatusHistory
│   ├── enums/        ActorType
│   └── dto/
├── maps/            controller/, service/, model/, dto/, google/, ors/, nominatim/
├── platform/        security, error handling — cross-cutting, owned by no feature
└── shared/          primitives used by more than one feature
```

As modules arrive they are siblings: `trip/`, `dispatch/`, `pricing/`, `payment/`, `payout/`,
`wallet/`, `promotion/`, `notification/`, `invoice/`, `shuttle/`, `support/`, `admin/`, `audit/`.

## Important separation

`entity/`, `enums/` and `model/` must not depend on:
- Spring, in any form
- email SDKs, payment SDKs, HTTP types

JPA annotations are the one accepted exception: the entities are the domain model, and a second
set of mapping classes would be two models to keep in step.

Inside a feature, calls only go down: a controller uses services, never a repository; only services
and scheduled jobs touch repositories. A feature should reach another feature through its
**service**. That last rule is not yet enforced: some services still read another feature's
repository directly, which is the next thing to tidy.

The layering and the Spring-free rule are enforced by `PackageStructureTest` (ArchUnit), so a
violation fails the build rather than waiting to be noticed in review.

## Async processing

Use asynchronous processing for:
- notifications
- receipt generation
- payout initiation
- webhook follow-up work
- analytics/event processing
- non-critical external API calls

Do not make the core trip state machine dependent on an email provider being available.
