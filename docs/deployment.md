# Deployment

The flow reaches the tenant through the **Git integration of Integration Suite**. There is no separate build: the top-level folder `Supplier_API/` is the artifact.

## One-time: bring `Supplier_API` into the tenant

1. Fork or copy this repository into a GitHub account the tenant can reach, and set the backend address and defaults for your system in `Supplier_API/src/main/resources/parameters.prop` (see [s4-backend-setup.md](s4-backend-setup.md)).
2. In an integration package of your choice: **Edit → Artifacts → Add → Integration Flow → Git Import**. The dialog asks for a GitHub **Personal Access Token** (typed by a person, never stored in the repository), then **Repository Name**, **Branch** (`main`) and **Integration Flow** (`Supplier_API`). Choose **Add**, then **Save** the package. Import from `main`: selecting a branch with a `/` in its name (`feature/...`) fails with "Error in fetching artifacts from the given repository for the branch".
3. Open the flow and check the items in *First pull checklist* below.
4. Store the technical user of the backend as **User Credentials** under the name given in the parameter *SAP Credential Name*.
5. **Deploy**, then run `./scripts/test.ps1` (macOS, Linux: `./scripts/test.sh`).

## Per change

1. Change files in the repository, run `./scripts/test.ps1 -Unit`, commit and push.
2. In the tenant: package → **Artifacts** → row menu (**…**) of the flow → **Git Pull**, then **Deploy** from the same menu. The artifact row shows the bound repository and branch.
3. Wait until the runtime status is *Started*, then run `./scripts/test.ps1` (add `-Write` for the create and change tests).

**Do not edit the flow in the tenant** (editor or Configure). A tenant copy that was changed there can neither be pushed ("Your artifact is behind the latest commits on the <main> branch") nor pulled ("The pull operation cannot be performed due to conflicts with the remote integration flow"), even when `main` holds the same change. Change system-specific defaults in `parameters.prop` in the repository instead.

If the tenant copy has diverged anyway: package → **Edit** → select the artifact → **Delete**, then import it again from `main` as in the one-time step, **Save** and **Deploy**. Whether the deployed runtime keeps answering between the delete and the new deployment was not checked.

## First pull checklist

The flow XML of `Supplier_API` was authored in the repository, not exported from a tenant. On the first pull, confirm in the editor:

| Check | Expected |
|---|---|
| Flow opens without validation errors | 1 sender, 3 receivers (`S4_Token`, `S4_Write`, `S4_Query`), router with *Write*, *Query*, default *Rejected*, and the exception subprocess; *Prepare Write Request* is a script step with function `prepareWrite` |
| HTTP receiver adapters | Address (token and write end in `${property.tokenPath}` and `${property.odataPath}`), query, method (GET / POST / GET), credential name, proxy type, timeout and **Throw Exception on Failure = off** are filled. The adapter version in the XML is 1.17.0; if the tenant offers a different version, let the editor migrate it. |
| Request / response header allow-lists | Token: request `Accept\|x-csrf-token`, response `x-csrf-token`. Write: request `Accept\|Content-Type\|x-csrf-token`. Query: request `Accept`. |
| Runtime configuration | HTTP Session Handling = *On Exchange*; Allowed Headers = `Accept\|Content-Type\|Accept-Language` |
| Configure dialog | All 18 parameters are listed |

Status: Git Import, Git Pull into an unedited artifact, Deploy and the delete-and-import-again recovery were all run on a Cloud Integration tenant; the flow opened with all steps, receivers and parameters as listed above.

## Automating the pull

SAP documents Git Pull as an editor operation; no public API for it was found. Options:

1. **Manual** pull as above.
2. **Browser automation** of *row menu → Git Pull → Deploy*, followed by the test script. Needs a signed-in browser session. Git Import, Git Pull and Git Push each ask for a Personal Access Token every time; a person pastes it and the steps around it can be automated.
3. Not used here: the Integration Content OData API (upload and deploy with a service key) would bypass the Git integration and leave tenant and repository out of sync.
