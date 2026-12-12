# Architecture

## Pattern

A facade iFlow owns the public contract and all knowledge of the Business Partner model. The backend exposes only the SAP-delivered `API_BUSINESS_PARTNER` service.

Design rules:

- **Contract first.** `api/openapi/supplier-api.yaml` is the source of truth; scripts and tests follow it.
- **Clean core.** No Z objects in S/4. Anything customer-specific (grouping, roles, default org units, accounts) is an externalized parameter of the iFlow.
- **Mapping in Groovy, tested locally.** Two scripts, no shared state, no CPI-only APIs beyond `Message`.
- **Nothing invalid reaches the backend.** Routing and validation happen before any backend call and produce the same error format as backend failures.
- **No OData leaks.** Responses never contain `d`, `results`, `__metadata`; backend messages are passed on only as `error.details`.

## Flow (`Supplier_API`)

The steps of the integration flow, as they appear in the editor:

```mermaid
flowchart TD
    start(["HTTPS<br/>/supplier-api/v1/*"]) --> config["Load<br/>Configuration"]
    config --> prepare["Prepare<br/>Request"]
    prepare --> op{"Operation?"}
    op -- "create" --> token["Fetch<br/>CSRF Token"]
    token --> restore["Restore<br/>Create Request"]
    restore --> create["Create<br/>Business Partner"]
    create --> mapCreate["Map Create<br/>Response"]
    mapCreate --> endCreate(["201"])
    op -- "query" --> read["Read<br/>Business Partner"]
    read --> mapQuery["Map Query<br/>Response"]
    mapQuery --> endQuery(["200"])
    op -- "rejected" --> endRejected(["4xx"])
    subgraph exception["Exception Subprocess"]
        direction TB
        errorStart(["Error"]) --> mapException["Map<br/>Exception"]
        mapException --> endException(["500, 503, 504"])
    end
```

| Step | Does |
|---|---|
| Load Configuration | Content Modifier: externalized parameters to properties `cfg*` |
| Prepare Request | `PrepareRequest.groovy`: route, validate, build the OData path, query and body. An invalid request leaves here with its 4xx error as body (operation *rejected*). |
| Fetch CSRF Token | `GET` on the service root with `x-csrf-token: Fetch` |
| Restore Create Request | Content Modifier: body and `POST` URI back in place |
| Create Business Partner | `POST A_BusinessPartner` (deep insert) |
| Read Business Partner | `GET` with dynamic path and query; serves read and search |
| Map Create Response, Map Query Response | `MapResponse.groovy`: supplier JSON, or the error for a backend 4xx/5xx |
| Map Exception | `MapResponse.groovy`, function `handleException`: anything that throws (backend unreachable, timeout, script defect) |

A create, call by call:

```mermaid
sequenceDiagram
    autonumber
    participant C as Caller
    participant F as Supplier API flow
    participant S as S/4HANA
    C->>F: POST /suppliers (JSON)
    F->>F: Validate, apply defaults, build deep insert
    alt request not valid
        F-->>C: 400 with details, nothing sent to S/4HANA
    else request valid
        F->>S: GET service root (x-csrf-token: Fetch)
        S-->>F: Token and session cookie
        F->>S: POST A_BusinessPartner (deep insert)
        alt created
            S-->>F: 201 business partner
            F-->>C: 201 supplier and Location header
        else data rejected
            S-->>F: 400 with messages
            F-->>C: 422 with one detail per message
        end
    end
```

- HTTP session handling is **On Exchange**, so the CSRF token and its session cookie are reused by the POST.
- The three HTTP receivers do **not** throw on HTTP errors. A backend 4xx/5xx arrives in `MapResponse.groovy` with `CamelHttpResponseCode` set and is mapped there, so backend errors and backend successes take the same path. Only what throws (no connection, timeout, a defect in a script) ends in the exception subprocess, which answers in the same error format instead of the platform's plain-text 500. It ends with a normal end event so that the status code and the JSON body reach the caller; such calls therefore show as *Completed* in message monitoring and are found by their custom status (the error code).
- The sender's `CamelHttpPath` / `CamelHttpQuery` / `CamelHttpUri` / `CamelHttpMethod` headers are overwritten in `PrepareRequest.groovy`; otherwise they would leak into the receiver call.

## Field mapping (v1)

| Canonical | `API_BUSINESS_PARTNER` |
|---|---|
| `id` | `A_BusinessPartner.BusinessPartner` |
| `supplierNumber` | `A_BusinessPartner.Supplier` (or `to_Supplier.Supplier`) |
| `category` organization / person | `BusinessPartnerCategory` 2 / 1 |
| `name`, `name2` | `OrganizationBPName1`, `OrganizationBPName2` (read: `BusinessPartnerFullName`) |
| `firstName`, `lastName` | `FirstName`, `LastName` |
| `searchTerm` | `SearchTerm1` (upper case) |
| `language` | `CorrespondenceLanguage`, address `Language` |
| `grouping` | `BusinessPartnerGrouping` (default: parameter *Default BP Grouping*) |
| `roles` | `to_BusinessPartnerRole.BusinessPartnerRole`. Create: optional; when given it replaces the default from parameter *Supplier BP Roles* (`FLVN00` FI vendor, `FLVN01` supplier). It does not change which company code or purchasing data is sent. |
| `address.*` | `to_BusinessPartnerAddress[0]`: `StreetName`, `HouseNumber`, `PostalCode`, `CityName`, `Region`, `Country` |
| `address.phone`, `address.email` | `to_PhoneNumber.PhoneNumber`, `to_EmailAddress.EmailAddress` (default entry) |
| `taxNumbers[].type/number` | `to_BusinessPartnerTax`: `BPTaxType`, `BPTaxNumber` |
| `accountGroup`, `blocked.*` | `to_Supplier`: `SupplierAccountGroup`, `PostingIsBlocked`, `PurchasingIsBlocked`, `PaymentIsBlockedForSupplier`; `BusinessPartnerIsBlocked` |
| `companyCodes[]` | `to_Supplier/to_SupplierCompany`: `CompanyCode`, `ReconciliationAccount`, `PaymentTerms`, `PaymentMethodsList`, `SupplierIsBlockedForPosting` |
| `purchasingOrgs[]` | `to_Supplier/to_SupplierPurchasingOrg`: `PurchasingOrganization`, `PurchaseOrderCurrency`, `PaymentTerms`, `IncotermsClassification`, `IncotermsLocation1`, `PurchasingIsBlockedForSupplier` |

Search: `A_BusinessPartner?$filter=Supplier ne '' and ...` with `name` → `substringof(..., BusinessPartnerFullName)`, `searchTerm` → `substringof(..., SearchTerm1)`, `supplierNumber` → `Supplier eq`, `category` → `BusinessPartnerCategory eq`.

## Create: what is defaulted, and examples

A create needs only a name and an address. Everything else is optional and falls back to a parameter of the flow:

| Request field | Left out | Sent as `[]` | Given |
|---|---|---|---|
| `grouping` | *Default BP Grouping* (`BP03`) | n/a | used as is |
| `roles` | *Supplier BP Roles* (`FLVN00`, `FLVN01`) | rejected (400) | exactly these roles |
| `companyCodes` | one entry for *Default Company Code* (`1710`) | no company code data | these entries |
| `purchasingOrgs` | one entry for *Default Purchasing Org* (`1710`) | no purchasing data | these entries |

Within an entry, a missing value is filled only for the default organization: *Default Reconciliation Account* (`21100000`) and *Default Company Payment Terms* (`NT30`) for the default company code; *Default Order Currency* (`USD`) and *Default Purchasing Payment Terms* (`0001`) for the default purchasing organization. An entry for any other organization is sent exactly as given.

The two vendor roles and their data: `FLVN00` (FI vendor) goes with `companyCodes`, `FLVN01` (supplier) goes with `purchasingOrgs`. The facade does not couple them: a caller who wants one role only sends that role and `[]` for the other level.

| Example | File in `api/examples` | Bruno request in `supplier-api/examples` |
|---|---|---|
| Minimal, all defaults | `create-supplier-minimal-request.json` | `01-minimal-defaults` |
| Both roles, every value explicit | `create-supplier-request.json` | `02-full-explicit` |
| FI vendor only (`FLVN00`) | `create-supplier-fi-vendor-request.json` | `03-fi-vendor-only` |
| Purchasing only (`FLVN01`) | `create-supplier-purchasing-request.json` | `04-purchasing-only` |
| Other organization (`1010`) with tax number | `create-supplier-germany-request.json` | `05-other-organization` |

The example files are checked by the unit tests. Each Bruno example creates one `ZTEST` supplier when sent.

All five were run against an S/4HANA 2025 system and checked in `BUT100`, `LFB1` and `LFM1`: a single role creates only that role and only the requested level, and explicit terms, payment methods, incoterms and the tax number are stored as sent.

The 201 response of a create has no `supplierNumber`; it is available on the following read.

## Errors

The caller's view (format, every code, what to do) is in [api-guide.md](api-guide.md#when-something-goes-wrong). This is where each error is produced.

| Situation | Produced in | HTTP | `error.code` |
|---|---|---|---|
| Create payload incomplete, wrong or with unknown fields | `PrepareRequest.groovy` | 400 | `VALIDATION_FAILED` (`details[]`: `field`, `code`, `message`) |
| Create body empty or not a JSON object | `PrepareRequest.groovy` | 400 | `INVALID_JSON` |
| Search parameter unknown or invalid | `PrepareRequest.groovy` | 400 | `INVALID_QUERY` (`details[]`) |
| Id cannot be a business partner number | `PrepareRequest.groovy` | 400 | `INVALID_ID` |
| Unknown path | `PrepareRequest.groovy` | 404 | `RESOURCE_NOT_FOUND` |
| Method not supported on the path | `PrepareRequest.groovy` | 405 + `Allow` | `METHOD_NOT_ALLOWED` |
| Create with a `Content-Type` that is not JSON | `PrepareRequest.groovy` | 415 | `UNSUPPORTED_MEDIA_TYPE` |
| Backend 404 on a read, or BP without supplier | `MapResponse.groovy` | 404 | `SUPPLIER_NOT_FOUND` |
| Backend 400 with business messages | `MapResponse.groovy` | 422 | `BACKEND_VALIDATION_FAILED` (`details[]`: one `BACKEND_MESSAGE` per message, with `backendCode`) |
| Backend 400 with gateway messages only (`/IWFND/`, `/IWBEP/`): the facade built a bad request | `MapResponse.groovy` | 502 | `BACKEND_ERROR` |
| Backend 401 / 403 (technical user, authorizations, CSRF) | `MapResponse.groovy` | 502 | `BACKEND_AUTHORIZATION_FAILED` |
| Backend 404 on search or create (service path wrong), other 5xx, unreadable payload | `MapResponse.groovy` | 502 | `BACKEND_ERROR` |
| Backend 429 / 503 | `MapResponse.groovy` | 503 + `Retry-After` | `BACKEND_UNAVAILABLE` |
| Backend 408 / 504 | `MapResponse.groovy` | 504 | `BACKEND_TIMEOUT` |
| Connection refused, unknown host, TLS failure | `handleException` | 503 + `Retry-After` | `BACKEND_UNAVAILABLE` |
| Receiver timeout (parameter *Backend Timeout (ms)*) | `handleException` | 504 | `BACKEND_TIMEOUT` (`retryable` false on create) |
| Any other exception | `handleException` | 500 | `INTERNAL_ERROR` |

Rules the scripts follow:

- **4xx only for what the caller can fix.** Anything else is 5xx without internal texts; the exception text goes to the property `errorCause` of the message processing log.
- **One envelope.** `code`, `message`, `retryable`, `correlationId`, optional `details`. Both scripts build it the same way; `ErrorExamplesSpec` compares their output with `api/examples/errors`.
- **Correlation.** `correlationId` and the `X-Correlation-ID` header are the message processing log ID (`SAP_MessageProcessingLogID`). The error code is written to `SAP_MessageProcessingLogCustomStatus`.
- **Backend messages.** Passed on as `details` with their message ID in `backendCode`; framework messages are dropped. `knownBackendMessages()` in `MapResponse.groovy` rewords messages that only make sense to an SAP user and ties them to a request field. It holds what was actually met (`R1/091`, grouping with external numbering); extend it when a new message turns up in a test or in the gateway error log.
- **Unknown fields are rejected** (`UNKNOWN_FIELD`), because a misspelled optional field would otherwise be dropped and replaced by a default. The read-only fields of a supplier (`id`, `supplierNumber`, `accountGroup`, `blocked`, `addressId`, ...) are accepted and ignored, so the result of a read can be sent to a create.
- **A timed-out create is not retryable.** The business partner API has no idempotency key, so the facade cannot know whether the supplier exists.

Finding a call (support): search the `correlationId` as Message ID in the message monitor of the integration tenant (Monitor > Integrations and APIs > Monitor Message Processing). Rejected and failed calls carry their error code as custom status, so they can also be filtered by `VALIDATION_FAILED`, `BACKEND_ERROR` and so on. For technical failures the cause is in the property `errorCause` of the message processing log; it is never sent to the caller. The messages of the ERP system are in its gateway error log (`/IWFND/ERROR_LOG`).

Not covered: `401` / `403` for the caller's own credentials are answered by the platform before the flow runs, with the platform's body. A failing CSRF token fetch is not checked on its own; the create that follows fails with 403 and is reported as `BACKEND_AUTHORIZATION_FAILED`.

## Assumptions still to be confirmed against the live service

These come from the entity model, not from a live call:

1. `BusinessPartnerFullName`, `SearchTerm1` and `Supplier` are filterable on `A_BusinessPartner`, and `Supplier eq` applies the leading-zero conversion for numeric account numbers.
2. The deep insert accepts plain JSON arrays for navigation properties and returns the nested entities in the 201 response.
3. A BP created with roles `FLVN00` / `FLVN01` and no explicit `to_Supplier` gets its supplier through CVI synchronously.

The Bruno folders `supplier-api/read` and `supplier-api/write` cover all three.

Status: `supplier-api/read` passes against a deployed flow on S/4HANA 2025. That confirms the filters on `Supplier ne ''`, `BusinessPartnerFullName` and `BusinessPartnerCategory`, and the read with `$expand`. `supplier-api/write` passes too, and the created BP was checked in `BUT000`, `BUT100`, `CVI_VEND_LINK`, `LFA1`, `LFB1` and `LFM1`. That confirms assumptions 2 and 3 and the `SearchTerm1` filter. The error answers are confirmed for every 4xx code and for 422 (`R1/091`, nothing written to `BUT000`), with `X-Correlation-ID` on every answer and `Allow` on the 405. Still open: the `Supplier eq` filter, and the 500 / 503 / 504 answers of the exception subprocess, which are covered by unit tests only.

Two things the flow depends on, found while testing:

- *Restore Create Request* must set `Content-Type` and `Accept` again. They are lost after the CSRF token call, and the POST then fails with "malformed syntax" (`/IWCOR/CL_DS_PROC_DISPATCHER=>VALIDATE_CONTENT_TYPE`).
- *Default BP Grouping* must be a grouping with internal numbering (see `docs/s4-backend-setup.md`).

## Not in v1

Update (PATCH with ETag), bank details, block / unblock, search by country or company code (needs a pre-query on address or `A_SupplierCompany`), multiple addresses, partner functions, withholding tax.
