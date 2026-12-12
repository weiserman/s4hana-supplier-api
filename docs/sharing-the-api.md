# Sharing the API with partners

How an external vendor or partner gets what they need to integrate with S/4HANA through the Supplier API, and what to decide before they do.

## What a partner gets

One package, built from this repository:

```powershell
./scripts/build-api-package.ps1 -Html -ServerUrl https://<address partners call>/supplier-api/v1 -ContactName 'Supplier API team' -ContactEmail <support mailbox>
```

On macOS and Linux the same package comes from `./scripts/build-api-package.sh --html --server-url ... --contact-name ... --contact-email ...`.

| File in `dist/supplier-api` (also as `dist/supplier-api-v<version>.zip`) | For |
|---|---|
| `supplier-api.openapi.yaml` | The contract as one self-contained OpenAPI 3.0 file. Imports into Postman, Bruno, Insomnia and Swagger UI, and feeds client generators such as OpenAPI Generator. |
| `README.md` | [api-guide.md](api-guide.md) without its internal blocks: the supplier in plain words, every error code, how to retry. |
| `examples/` | Request and answer examples, one answer per error code. |
| `index.html` (with `-Html`) | The contract as a reference page to read in a browser: every call with its fields, examples and errors. Needs an internet connection when opened, because it loads its viewer from Redocly's CDN. |

The contract in `api/openapi` is the source and stays the one place to edit. It refers to the example files, which standard OpenAPI tools do not follow, so the script writes every example into the packaged copy and stops if a reference is left over. `-ServerUrl`, `-TokenUrl`, `-ContactName` and `-ContactEmail` stamp the real address and support contact into the copy; without them the placeholders stay. `-Html` needs Node.js and access to npm: it runs the Redocly CLI, which lints the packaged contract first and stops the build on an error. `dist/` is not committed: build it per release.

Nothing in the package names the tenant, the integration flow, S/4 objects or credentials. Keep it that way: partner-facing text goes into the contract and the guide; anything about the inside goes into [architecture.md](architecture.md) or into a block between `<!-- internal:start -->` and `<!-- internal:end -->` in the guide, which the script removes.

## How a partner reaches the API

| | A. Directly on Cloud Integration | B. Through API Management (recommended for external parties) |
|---|---|---|
| Address | The runtime address of the tenant, `/http/supplier-api/v1` | An API proxy with its own address in front of the integration flow |
| Credentials | One service key (client ID and secret) per partner, on a service instance with the role the sender adapter asks for (parameter *Sender User Role*) | An application per partner in Developer Hub; the partner gets an API key or OAuth client there |
| Limiting a partner | Not possible per operation; everyone with the role can search, read, create and change | Policies on the proxy: verify the key, quota, spike arrest, allowed methods and paths |
| Onboarding | By hand: create the key, send it over a secure channel, send the package | Self-service: the partner signs up in Developer Hub, reads the documentation there and subscribes to a product |
| Documentation | The package | The same OpenAPI file, shown in Developer Hub |
| Effort | None beyond what exists | API Management capability, an API provider for Cloud Integration, the proxy, a product |
| Fits | A pilot with one or two trusted partners | Several partners, or anyone outside the company network |

Route B in Integration Suite terms: create an API provider of type Cloud Integration, create an API proxy from the deployed `Supplier_API` endpoint, attach `supplier-api.openapi.yaml` as its definition, add policies, put the proxy into a product and publish the product to Developer Hub (SAP Help: *Creating an API Proxy using SAP Cloud Integration API Provider*, *Discover and Publish APIs From Integration Suite on Developer Hub*). Whether API Management is activated in the reference tenant has not been checked.

## Decide before the first partner

1. **What a partner may see.** Search and read return every supplier, with address, tax numbers and payment terms. That is right for an internal system and wrong for a vendor, who would see its competitors. Either give vendors create only (possible with route B, by allowing only `POST /suppliers` on their product) or add scoping to the flow first. The API has no notion of "the caller's own supplier" today.
2. **What a partner may create.** A create writes a supplier straight into the ERP system with the defaults of the installation, without approval. If vendor-submitted data needs a check first, the create has to end in a request or a blocked supplier instead; that is a change to the flow, not to the documentation. A change (`PATCH /suppliers/{id}`) is stored the same way, for any supplier whose id the caller knows; with route B it can be left out of a partner's product.
3. **A test system.** Partners need an address that does not write into production, with the same contract. The package can be built once per environment with a different `-ServerUrl`.
4. **Credentials.** One set per partner, never shared, sent separately from the package, with a way to revoke them.
5. **Limits.** A quota per partner, so that a faulty client cannot load the ERP system. Only route B offers this.
6. **Support.** A contact for the package (`-ContactName`, `-ContactEmail`). Partners quote the `correlationId`; how to find a call with it is in [architecture.md](architecture.md#errors).
7. **Changes.** The address carries the version (`/v1`). Within a version only additions are made (new optional fields, new error codes); the contract tells partners to ignore what they do not know. Anything else is a `/v2` next to `/v1`. Raise `info.version` in the contract with every release and send the new package.
8. **Personal data.** Suppliers of category `person` are personal data; who may receive them outside the company is a data protection question, not a technical one.

## Status

The packaged contract passes the Redocly linter (recommended rules) as valid OpenAPI, with one warning: `info` has no `license`. The MIT licence of this repository covers the code, not the terms under which you offer your API to partners; add `license` to the contract once those are decided. `index.html` was rendered from it with the `-Html` switch of the PowerShell script on Windows and opens with all four calls, the glossary and the error table. The page is prerendered and reads without JavaScript; its search and expanding sections load the Redoc script from `cdn.redocly.com`, so it is not fully self-contained. The shell script `build-api-package.sh` produces byte-identical files to the PowerShell script for the same options (compared in Git Bash on Windows, with and without options); it has not been run on a Mac, and its `--html` switch has not been run either.
