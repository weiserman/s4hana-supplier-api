# Supplier API for SAP S/4HANA

A ready-to-deploy REST API for supplier master data, running on SAP Integration Suite in front of S/4HANA. Callers search, read, create and change suppliers with one flat JSON document and plain-language errors. The SAP specifics (business partner roles, deep inserts, CSRF tokens, OData) stay inside the integration flow, and the backend stays clean: standard API and configuration only, no custom ABAP.

```mermaid
flowchart LR
    subgraph callers["Callers"]
        app["Internal apps<br/>and portals"]
        partner["Vendors<br/>and partners"]
    end
    subgraph suite["SAP Integration Suite"]
        apim["API Management<br/>keys and quotas<br/>(optional)"]
        flow["Supplier API<br/>validate, map,<br/>translate errors"]
    end
    subgraph erp["SAP S/4HANA"]
        bp["API_BUSINESS_PARTNER<br/>standard service"]
    end
    app -- "REST, JSON" --> flow
    partner -- "REST, JSON" --> apim
    apim --> flow
    flow -- "OData V2" --> bp
```

## What is in the package

- **The API**: an integration flow (`Supplier_API`) that exposes four calls over the standard `API_BUSINESS_PARTNER` service.
- **A contract**: an [OpenAPI 3.0 definition](api/openapi/supplier-api.yaml) with examples for every call and every error.
- **A guide for callers**: the [API guide](docs/api-guide.md) explains the supplier and every error code without SAP vocabulary.
- **A partner package**: one command builds a self-contained OpenAPI file, a reference page and examples to hand to external integrators.
- **Tests**: unit tests for the mapping logic and an API test collection that runs against a deployed tenant.

## The API

| Call | Does |
|---|---|
| `GET /suppliers` | Search by `name`, `searchTerm`, `supplierNumber` or `category`, with paging |
| `GET /suppliers/{id}` | Read one supplier with address, tax numbers, accounting and purchasing data |
| `POST /suppliers` | Create a supplier in one call, including accounting and purchasing data |
| `PATCH /suppliers/{id}` | Change a supplier: send only the fields that change, get back the supplier with the change applied |

Base path `/supplier-api/v1`. JSON in and out. HTTP Basic or OAuth 2.0 client credentials.

The smallest create needs a name and an address; everything else comes from configurable defaults:

```json
{ "name": "Acme Industrial Supplies Inc.", "address": { "city": "Palo Alto", "country": "US" } }
```

Errors share one format and tell the caller what to change:

```json
{
  "error": {
    "code": "VALIDATION_FAILED",
    "message": "The supplier data is not valid. Correct the fields listed in details and send the request again.",
    "retryable": false,
    "correlationId": "AGk8Zr1mQwExampleMplId-00001",
    "details": [
      { "field": "address.country", "code": "INVALID_FORMAT", "message": "Use a two-letter ISO 3166-1 country code, for example US or DE." }
    ]
  }
}
```

Every answer carries an `X-Correlation-ID`. Details: [API guide](docs/api-guide.md).

## How it works

A request is checked before it reaches the ERP system, and every outcome comes back in the same shape:

```mermaid
flowchart LR
    req(["Request"]) --> check{"Request<br/>valid?"}
    check -- "no" --> e4["400 to 415<br/>what to correct,<br/>field by field"]
    check -- "yes" --> backend["Call S/4HANA"]
    backend --> answer{"Answer"}
    answer -- "success" --> ok["200 or 201<br/>supplier as JSON"]
    answer -- "data rejected" --> e422["422<br/>reason per message"]
    answer -- "failure or outage" --> e5["500 to 504<br/>retry hint"]
```

- **Clean core.** Nothing is created or changed in S/4HANA beyond a technical user and its authorizations.
- **Configurable.** Backend address, credentials and business defaults (grouping, roles, company code, purchasing organization, accounts, terms) are externalized parameters of the flow.
- **Reusable.** The same structure (contract, validation, mapping, error translation, tests) applies to other S/4HANA objects.

The steps inside the flow, the create and change sequences, field mapping and error mapping: [docs/architecture.md](docs/architecture.md).

## Getting started

**Requirements:** SAP Integration Suite with Cloud Integration, S/4HANA with `API_BUSINESS_PARTNER` activated, Java 17+ for the unit tests, [Bruno CLI](https://www.usebruno.com) for the API tests.

**Platforms:** every script exists twice with the same behaviour. On Windows use the `.ps1` scripts in PowerShell 7; on macOS and Linux use the `.sh` scripts. The examples below show PowerShell; the shell form is in the table.

1. **Prepare the backend.** Technical user, authorizations and the values to configure: [docs/s4-backend-setup.md](docs/s4-backend-setup.md).
2. **Deploy the flow.** Import `Supplier_API` from this repository through the Git integration of Integration Suite, set its parameters and deploy: [docs/deployment.md](docs/deployment.md).
3. **Test it.** Copy `bruno-api-tests/environments/integration-suite.bru.sample` to `integration-suite.bru`, enter the tenant address and credentials, then run:

```powershell
./scripts/test.ps1
```

| Windows (PowerShell 7) | macOS, Linux | Runs |
|---|---|---|
| `./scripts/test.ps1 -Unit` | `./scripts/test.sh --unit` | Unit tests only; no tenant needed |
| `./scripts/test.ps1` | `./scripts/test.sh` | Unit tests and the read-only API tests |
| `./scripts/test.ps1 -Write` | `./scripts/test.sh --write` | Also the create and change tests, which write test suppliers (search term `ZTEST`) to S/4HANA |
| `./scripts/test.ps1 -Folder supplier-api/examples` | `./scripts/test.sh --folder supplier-api/examples` | The five create examples, one test supplier each |

## Sharing with partners

```powershell
./scripts/build-api-package.ps1 -Html -ServerUrl https://<address partners call>/supplier-api/v1
```

(on macOS and Linux: `./scripts/build-api-package.sh --html --server-url https://...`) builds `dist/supplier-api` and a zip: the contract as one self-contained OpenAPI file, an HTML reference page, the caller guide and the examples, with nothing internal in them. How to give partners access (directly or through API Management) and what to decide first: [docs/sharing-the-api.md](docs/sharing-the-api.md).

## Repository

| Path | Content |
|---|---|
| `Supplier_API/` | The integration flow. Validation and mapping are in `src/main/resources/script/*.groovy`. |
| `api/` | OpenAPI contract and example payloads. |
| `tests/groovy/` | Unit tests for the flow scripts (Gradle wrapper, Spock). |
| `bruno-api-tests/` | API tests: `supplier-api/read`, `supplier-api/write`, `supplier-api/examples`. |
| `scripts/` | `test` runs the tests, `build-api-package` builds the partner package; each as `.ps1` (Windows) and `.sh` (macOS, Linux). |
| `docs/` | Guides, listed below. |

## Documentation

| Document | For |
|---|---|
| [API guide](docs/api-guide.md) | Anyone calling the API: fields, errors, retries |
| [Sharing the API](docs/sharing-the-api.md) | Handing the API to vendors and partners |
| [Architecture](docs/architecture.md) | Design, field mapping, defaults, error mapping |
| [S/4HANA backend setup](docs/s4-backend-setup.md) | Preparing a backend system |
| [Deployment](docs/deployment.md) | Bringing changes into the tenant |

## Scope

Version 1 covers search, read, create and change. Not included: removing roles or organization data, bank details, block and unblock, search by country or company code, multiple addresses, partner functions and withholding tax.

Verified end to end on SAP S/4HANA 2025 with SAP Integration Suite, from Windows. The `.sh` scripts were tested in Git Bash on Windows, where they produce the same package as the PowerShell scripts; they have not been run on a Mac yet. The answers for a backend outage or timeout (500, 503, 504) are covered by unit tests only.

## About

Built and maintained by [Decabase](https://decabase.com), a team of SAP builders. This is one of our [accelerators](https://decabase.com/accelerators): work from one project packaged as a starting point for the next. If you want it adapted to your landscape or extended to other S/4HANA objects, [talk to us](https://decabase.com/contact).

Released under the [MIT License](LICENSE). Provided as is; test it in a non-productive system first.

SAP, S/4HANA and SAP Integration Suite are trademarks or registered trademarks of SAP SE. This project is not affiliated with or endorsed by SAP.
