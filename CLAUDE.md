# Supplier API facade (SAP Integration Suite + S/4HANA)

Canonical Supplier REST API implemented as an Integration Suite iFlow in front of the standard `API_BUSINESS_PARTNER` OData V2 service. Start with `README.md`, `docs/api-guide.md` (caller's view) and `docs/architecture.md`.

## Rules

- **Clean core.** Never create or change ABAP objects, customizing or data in S/4 for this project unless the user explicitly asks. Look things up read-only. System-specific values go into externalized iFlow parameters.
- **Contract first.** Change `api/openapi/supplier-api.yaml` and `api/examples` before scripts; keep `docs/architecture.md` (field mapping, error table) in step.
- **iFlow scripts run on Groovy 2.4.** No Groovy 3+ syntax (lambdas, `!in`, `?[]`, `===`). Use `message.getHeaders()`, `message.getProperty()`, `message.setHeader()`; `removeHeader` does not exist on the CPI `Message`.
- **Every script change needs a unit test** in `tests/groovy` and must pass `./scripts/test.ps1 -Unit`.
- **Edit iFlows in this repository only, never in the tenant** (editor or Configure). A tenant-edited artifact can no longer be pushed or pulled and has to be deleted and re-imported (see `docs/deployment.md`).
- **iFlow XML (`*.iflw`) is fragile.** Change as little as possible, copy the format of existing elements, keep `parameters.prop` / `parameters.propdef` in sync with every `{{Parameter}}`, and check the file is well-formed XML.
- **Git dialogs in the tenant ask for a GitHub token every time.** Open the dialog, stop at the token field and let the user paste it; never type or store a token.
- **Deployment is via Integration Suite Git pull** (see `docs/deployment.md`), not via the Integration Content API.
- Bruno environment files (`bruno-api-tests/environments/*.bru`) hold credentials and are gitignored. Never print or commit them.
- `supplier-api/write` and `supplier-api/examples` Bruno requests create and change real suppliers (search term `ZTEST`) in S/4. Run them only when asked. `supplier-api/read` holds only requests that write nothing (its PATCH requests are rejected or change nothing).
- **Errors.** One envelope (`code`, `message`, `retryable`, `correlationId`, `details`), built in `PrepareRequest.groovy` (request problems) and `MapResponse.groovy` (backend answers, `handleException` for the exception subprocess). 4xx only for what the caller can fix; never put backend or exception text into a 5xx. Messages are written for non-SAP readers. A new code goes into the contract enum, `docs/api-guide.md` and `docs/architecture.md`.
- `api/examples/errors/*.json` are generated, not hand-written: `./gradlew test --tests '*ErrorExamplesSpec' -PupdateErrorExamples` in `tests/groovy`.
- **The contract and `docs/api-guide.md` go to external partners** (`./scripts/build-api-package.ps1`, see `docs/sharing-the-api.md`). Write them for a reader without SAP or project knowledge: no flow, tenant, parameter or S/4 object names. Internal remarks in the guide go between `<!-- internal:start -->` and `<!-- internal:end -->`. Examples in the contract stay as `{ $ref: '../examples/x.json' }` on an `example:` or `value:` line; the script inlines exactly that form.
- **`README.md` is the product overview**: what the package is, what is in it, how to deploy, test and share it. No dated status, test counts or history there; run results and open points go to the Status paragraphs in `docs/deployment.md`, `docs/architecture.md` and `docs/sharing-the-api.md`.
- **Scripts exist twice**: `scripts/*.ps1` (Windows, PowerShell 7) and `scripts/*.sh` (macOS, Linux; bash 3.2, POSIX awk and sed only). Change both together. `build-api-package` must give the same files from both: build into two folders and `diff -r` them.
- Create examples exist three times: `api/examples/create-supplier-*.json`, the named examples in the contract, and `bruno-api-tests/supplier-api/examples`. Change them together.
- **A change (`PATCH`) is a read followed by one `$batch`**: `prepareWrite` in `PrepareRequest.groovy` compares the request with the supplier just read and writes only the differences. S/4 saves a changeset asynchronously, so the answer is that read with the operations applied (`applyOperations`), never a read behind the write. A new changeable field needs the validation in `prepareUpdate`, the comparison in `updateOperations` and a case in `UpdateSupplierSpec`.

## Commands

| Task | Command |
|---|---|
| Unit tests | `./scripts/test.ps1 -Unit` (or `./gradlew test` in `tests/groovy`) |
| Read-only API tests | `./scripts/test.ps1` |
| Including create and change tests | `./scripts/test.ps1 -Write` |
| Create examples (5 suppliers) | `./scripts/test.ps1 -Folder supplier-api/examples` |
| Partner package (`dist/`) | `./scripts/build-api-package.ps1 -ServerUrl https://... ` |
| One Bruno folder | `bru run supplier-api/read -r --env integration-suite` from `bruno-api-tests/` |

## Backend

The delivered parameter defaults and the test data (`USSU-VN42K`, company code `1710`) are those of an S/4HANA 2025 system with SAP demo data. Requirements and the authorization checklist are in `docs/s4-backend-setup.md`.
