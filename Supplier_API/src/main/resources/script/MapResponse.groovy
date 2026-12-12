import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/*
 * Supplier API - Map Response
 *
 * Turns the API_BUSINESS_PARTNER (OData V2 JSON) response into the canonical supplier JSON.
 * The HTTP receivers are configured NOT to throw on HTTP errors, so backend errors arrive
 * here as a normal message with CamelHttpResponseCode >= 400 and are mapped to the
 * canonical error body.
 *
 *   operationDetail = read    -> supplier            (404 if the BP is not a supplier)
 *   operationDetail = search  -> { items, count, total, top, skip }
 *   operationDetail = create  -> supplier, HTTP 201, Location header
 *   operationDetail = update  -> supplier, HTTP 200. The backend answer is a $batch response:
 *                                the answers of the changeset, or of a read when nothing was to change.
 *                                After a changeset the supplier comes from the property expectedSupplier
 *                                (see prepareWrite), because the backend saves asynchronously.
 *
 * handleException is the entry point of the exception subprocess: anything that throws
 * (backend unreachable, timeout, a defect in a script) ends there and is answered in the
 * same error format instead of the platform's plain-text error.
 *
 * Error format and codes are documented in docs/api-guide.md. Rules followed here:
 *   - the caller can fix it          -> 4xx, with the reasons in details
 *   - the caller cannot fix it       -> 5xx, no internal texts, correlationId for support
 *   - retryable says whether sending the same request again can help
 *
 * Keep this file Groovy 2.4 compatible (Cloud Integration runtime).
 */
def Message processData(Message message) {
    def detail = text(message.getProperty('operationDetail'), 'read')
    def status = toInt(message.getHeaders().get('CamelHttpResponseCode'), 200)
    def raw = message.getBody(String) ?: ''

    def json
    try {
        json = raw.trim() ? new JsonSlurper().parseText(raw) : null
    } catch (Exception ignored) {
        json = null
    }

    def id = text(message.getProperty('supplierId'), '')
    def out
    if (detail == 'update') {
        out = mapUpdate(message, status, raw, json, id)
    } else if (status >= 400) {
        out = mapError(status, json, detail, id)
    } else if (!(json instanceof Map) || !(json.d instanceof Map)) {
        out = failure('BACKEND_ERROR')
    } else if (detail == 'search') {
        def items = results(json.d).collect { mapSummary(it) }
        def body = [items: items, count: items.size()]
        if (json.d.__count != null) body.total = toInt(json.d.__count, items.size())
        body.top = toInt(message.getProperty('pageTop'), items.size())
        body.skip = toInt(message.getProperty('pageSkip'), 0)
        out = [status: 200, body: body]
    } else if (detail == 'create') {
        def supplier = mapSupplier(json.d)
        message.setHeader('Location', 'suppliers/' + supplier.id)
        out = [status: 201, body: supplier]
    } else if (!json.d.Supplier) {
        out = failure('SUPPLIER_NOT_FOUND', "'${id}' exists as a business partner but is not set up as a supplier.".toString())
    } else {
        out = [status: 200, body: mapSupplier(json.d)]
    }

    respond(message, out)
    return message
}

// Entry point of the exception subprocess (script function "handleException").
def Message handleException(Message message) {
    def detail = text(message.getProperty('operationDetail'), '')
    def ex = message.getProperty('CamelExceptionCaught')
    def kind = classify(ex)

    def out
    if (kind == 'status') {
        // Only if a receiver is switched back to "Throw Exception on Failure".
        out = mapError(toInt(ex.getStatusCode(), 500), null, detail, text(message.getProperty('supplierId'), ''))
    } else if (kind == 'timeout') {
        out = timeout(detail)
    } else if (kind == 'unavailable') {
        out = failure('BACKEND_UNAVAILABLE')
    } else {
        out = failure('INTERNAL_ERROR')
    }

    // For support, visible in the message processing log. Never sent to the caller.
    message.setProperty('errorCause', describe(ex))
    respond(message, out)
    return message
}

def respond(Message message, Map out) {
    def cid = correlationId(message)
    if (out.body instanceof Map && out.body.error instanceof Map) {
        def err = out.body.error
        def ordered = [code: err.code, message: err.message, retryable: err.retryable]
        if (cid) ordered.correlationId = cid
        if (err.details) ordered.details = err.details
        out.body = [error: ordered]
        // Shown in message monitoring, so failed calls can be found by their error code.
        message.setProperty('SAP_MessageProcessingLogCustomStatus', err.code)
        if (out.status == 503) message.setHeader('Retry-After', '60')
    }
    message.setHeader('CamelHttpResponseCode', out.status)
    message.setHeader('Content-Type', 'application/json')
    message.setHeader('x-csrf-token', '')
    if (cid) message.setHeader('X-Correlation-ID', cid)
    message.setBody(JsonOutput.toJson(out.body))
}

// ---------------------------------------------------------------- update ($batch)

def mapUpdate(Message message, int status, String raw, Object json, String id) {
    // The read before the change failed (see prepareWrite in PrepareRequest.groovy): nothing was changed.
    def preRead = toInt(message.getProperty('preReadStatus'), 200)
    if (preRead >= 400) {
        return mapError(preRead, errorBody(text(message.getProperty('preReadBody'), '')), 'update', id)
    }
    // The $batch request as a whole was refused.
    if (status >= 400) {
        return mapError(status, json ?: errorBody(raw), 'update', id)
    }

    def parts = batchParts(raw)
    if (!parts) {
        return failure('BACKEND_ERROR')
    }
    // A changeset that fails is answered with one error for the whole changeset.
    def failed = parts.find { it.status >= 400 }
    if (failed) {
        return mapError(failed.status, errorBody(failed.body), 'update', id)
    }
    // Changed: the supplier as prepareWrite expects it after the save. Nothing to change: the read of the batch.
    def expected = text(message.getProperty('expectedSupplier'), '')
    def read = errorBody(expected ?: parts.last().body)
    if (!(read instanceof Map) || !(read.d instanceof Map)) {
        return failure('BACKEND_ERROR')
    }
    if (!expected && !read.d.Supplier) {
        return failure('SUPPLIER_NOT_FOUND', "'${id}' exists as a business partner but is not set up as a supplier.".toString())
    }
    return [status: 200, body: mapSupplier(read.d)]
}

// The single answers inside a $batch response, in order: [status, body].
def batchParts(String raw) {
    def parts = []
    def lines = (raw ?: '').split('\r?\n', -1) as List
    def i = 0
    while (i < lines.size()) {
        def m = (lines[i] =~ /^HTTP\/1\.[01] (\d{3})/)
        if (!m.find()) {
            i++
            continue
        }
        def status = Integer.parseInt(m.group(1))
        i++
        while (i < lines.size() && lines[i].trim()) i++      // headers of the answer
        def body = []
        while (i < lines.size() && !lines[i].startsWith('--')) {
            body << lines[i]
            i++
        }
        parts << [status: status, body: body.join('\n').trim()]
    }
    return parts
}

// A backend body as a map: JSON, or an OData error in XML (the default format inside a $batch).
def errorBody(String body) {
    def t = (body ?: '').trim()
    if (t.startsWith('{')) {
        try {
            return new JsonSlurper().parseText(t)
        } catch (Exception ignored) {
            return null
        }
    }
    if (!t.startsWith('<')) return null
    def lead = firstMatch(t, /<message[^>]*>([^<]*)<\/message>/)
    if (!lead) return null
    def details = []
    def m = (t =~ /(?s)<errordetail>(.*?)<\/errordetail>/)
    while (m.find()) {
        def block = m.group(1)
        details << [code    : firstMatch(block, /<code>([^<]*)<\/code>/) ?: '',
                    message : unescapeXml(firstMatch(block, /<message[^>]*>([^<]*)<\/message>/) ?: ''),
                    severity: firstMatch(block, /<severity>([^<]*)<\/severity>/) ?: 'error']
    }
    return [error: [code: firstMatch(t, /<code>([^<]*)<\/code>/) ?: '', message: [value: unescapeXml(lead)], innererror: [errordetails: details]]]
}

def firstMatch(String s, Object pattern) {
    def m = (s =~ pattern)
    return m.find() ? m.group(1) : null
}

def unescapeXml(String s) {
    return s.replace('&lt;', '<').replace('&gt;', '>').replace('&quot;', '"').replace('&apos;', "'").replace('&amp;', '&')
}

// ---------------------------------------------------------------- success mapping

def mapSupplier(Map d) {
    def supplier = (d.to_Supplier instanceof Map && !d.to_Supplier.__deferred) ? d.to_Supplier : [:]
    def addresses = results(d.to_BusinessPartnerAddress)

    def out = [:]
    out.id = d.BusinessPartner
    out.supplierNumber = d.Supplier ?: supplier.Supplier
    out.category = categoryName(d.BusinessPartnerCategory)
    out.name = displayName(d)
    out.name2 = d.OrganizationBPName2
    out.firstName = d.FirstName
    out.lastName = d.LastName
    out.searchTerm = d.SearchTerm1
    out.grouping = d.BusinessPartnerGrouping
    out.accountGroup = supplier.SupplierAccountGroup
    out.language = d.CorrespondenceLanguage
    out.blocked = [
        central   : d.BusinessPartnerIsBlocked == true,
        posting   : supplier.PostingIsBlocked == true,
        purchasing: supplier.PurchasingIsBlocked == true,
        payment   : supplier.PaymentIsBlockedForSupplier == true
    ]
    out.roles = results(d.to_BusinessPartnerRole).collect { it.BusinessPartnerRole }
    out.address = addresses ? mapAddress(addresses[0]) : null
    out.taxNumbers = results(d.to_BusinessPartnerTax).collect {
        prune([type: it.BPTaxType, number: it.BPTaxNumber ?: it.BPTaxLongNumber])
    }
    out.companyCodes = results(supplier.to_SupplierCompany).collect {
        prune([
            companyCode          : it.CompanyCode,
            reconciliationAccount: it.ReconciliationAccount,
            paymentTerms         : it.PaymentTerms,
            paymentMethods       : it.PaymentMethodsList,
            postingBlocked       : it.SupplierIsBlockedForPosting == true,
            markedForDeletion    : it.DeletionIndicator == true
        ])
    }
    out.purchasingOrgs = results(supplier.to_SupplierPurchasingOrg).collect {
        prune([
            purchasingOrg    : it.PurchasingOrganization,
            currency         : it.PurchaseOrderCurrency,
            paymentTerms     : it.PaymentTerms,
            incoterms        : it.IncotermsClassification,
            incotermsLocation: it.IncotermsLocation1,
            purchasingBlocked: it.PurchasingIsBlockedForSupplier == true,
            markedForDeletion: it.DeletionIndicator == true
        ])
    }
    return prune(out)
}

def mapSummary(Map d) {
    def addresses = results(d.to_BusinessPartnerAddress)
    return prune([
        id            : d.BusinessPartner,
        supplierNumber: d.Supplier,
        category      : categoryName(d.BusinessPartnerCategory),
        name          : displayName(d),
        searchTerm    : d.SearchTerm1,
        grouping      : d.BusinessPartnerGrouping,
        blocked       : d.BusinessPartnerIsBlocked == true,
        address       : addresses ? mapAddress(addresses[0]) : null
    ])
}

def mapAddress(Map a) {
    def phones = results(a.to_PhoneNumber)
    def emails = results(a.to_EmailAddress)
    def phone = phones.find { it.IsDefaultPhoneNumber == true } ?: (phones ? phones[0] : null)
    def email = emails.find { it.IsDefaultEmailAddress == true } ?: (emails ? emails[0] : null)
    return prune([
        addressId  : a.AddressID,
        street     : a.StreetName,
        houseNumber: a.HouseNumber,
        postalCode : a.PostalCode,
        city       : a.CityName,
        region     : a.Region,
        country    : a.Country,
        language   : a.Language,
        phone      : phone ? phone.PhoneNumber : null,
        email      : email ? email.EmailAddress : null
    ])
}

// ---------------------------------------------------------------- error mapping

// code -> HTTP status, whether the same request can be sent again, default message.
def catalogue() {
    return [
        SUPPLIER_NOT_FOUND          : [404, false, 'No supplier with this id exists.'],
        CONFLICT                    : [409, true, 'The supplier was changed by somebody else while your change was being made. ' +
                'Nothing was changed. Send the request again.'],
        BACKEND_VALIDATION_FAILED   : [422, false, 'The ERP system did not accept the supplier data. The reasons are listed in details.'],
        INTERNAL_ERROR              : [500, false, 'The API failed unexpectedly. This is not caused by your request. ' +
                'If it happens again, contact support and quote the correlationId.'],
        BACKEND_ERROR               : [502, false, 'The ERP system returned an error the API could not handle. This is not caused by your request. ' +
                'Contact support and quote the correlationId.'],
        BACKEND_AUTHORIZATION_FAILED: [502, false, 'The API could not sign in to the ERP system, or is not permitted to do this there. ' +
                'This is a configuration problem of the API, not of your request. Contact support and quote the correlationId.'],
        BACKEND_UNAVAILABLE         : [503, true, 'The ERP system cannot be reached at the moment. Try again in a minute.'],
        BACKEND_TIMEOUT             : [504, true, 'The ERP system did not answer in time. Try again.']
    ]
}

// Backend messages with a plain-language replacement and, where known, the request field
// they are about. Only messages actually seen are listed; add entries as they are met.
def knownBackendMessages() {
    return [
        'R1/091': [field  : 'grouping',
                   message: 'This grouping expects the caller to supply the supplier id, which this API does not do. ' +
                           'Leave grouping out, or use a grouping with automatic numbering.']
    ]
}

def mapError(int status, Object json, String detail, String id) {
    def err = (json instanceof Map && json.error instanceof Map) ? json.error : [:]
    def reasons = backendMessages(err).collect { backendDetail(it) }

    if (status == 404) {
        // A missing supplier on a read or update. On search or create a 404 means the service path is wrong.
        return detail in ['read', 'update'] ? failure('SUPPLIER_NOT_FOUND', "No supplier with id '${id}' exists.".toString()) : failure('BACKEND_ERROR')
    }
    if (status == 409 || status == 412 || status == 423) {
        // 412: the ETag sent with the change no longer matches, so the supplier was changed in between.
        return failure('CONFLICT')
    }
    if (status == 400) {
        // With business messages the data was rejected and the caller can correct it.
        // Without, the backend did not understand the request itself: a defect on our side.
        return reasons ? failure('BACKEND_VALIDATION_FAILED', null, reasons) : failure('BACKEND_ERROR')
    }
    if (status == 401 || status == 403) {
        // Technical user / authorization problem between facade and backend: not the caller's fault.
        return failure('BACKEND_AUTHORIZATION_FAILED')
    }
    if (status == 408 || status == 504) {
        return timeout(detail)
    }
    if (status == 429 || status == 503) {
        return failure('BACKEND_UNAVAILABLE')
    }
    return failure('BACKEND_ERROR', null, reasons)
}

// A create that timed out may have gone through, so it must not be repeated blindly.
// An update can be repeated: only what still differs is written.
def timeout(String detail) {
    if (detail == 'create') {
        return failure('BACKEND_TIMEOUT', 'The ERP system did not answer in time. The supplier may or may not have been created. ' +
                'Search for it before sending the request again.', null, false)
    }
    if (detail == 'update') {
        return failure('BACKEND_TIMEOUT', 'The ERP system did not answer in time. The change may or may not have been made. ' +
                'Sending the same request again is safe.')
    }
    return failure('BACKEND_TIMEOUT')
}

// Business messages of an OData V2 error: the leading message plus innererror.errordetails,
// without duplicates and without messages of the gateway framework itself.
def backendMessages(Map err) {
    def all = []
    def lead = err.message instanceof Map ? err.message.value : err.message
    if (lead) all << [code: text(err.code, ''), message: lead.toString(), severity: 'error']
    if (err.innererror instanceof Map && err.innererror.errordetails instanceof List) {
        err.innererror.errordetails.findAll { it instanceof Map && it.message }.each {
            all << [code: text(it.code, ''), message: it.message.toString(), severity: text(it.severity, 'error')]
        }
    }
    def business = all.findAll { !isFramework(it.code) }.unique { it.code + '|' + it.message }
    def errors = business.findAll { it.severity == 'error' }
    return errors ?: business
}

def isFramework(String code) {
    return code.startsWith('/IWBEP/') || code.startsWith('/IWFND/') || code.startsWith('/IWCOR/') || code.contains('CX_')
}

def backendDetail(Map m) {
    def known = knownBackendMessages()[m.code]
    def d = [:]
    if (known && known.field) d.field = known.field
    d.code = 'BACKEND_MESSAGE'
    d.message = known ? known.message : m.message
    if (m.code) d.backendCode = m.code
    if (known) d.backendMessage = m.message
    return d
}

def failure(String code, String msg = null, List details = null, Boolean retryable = null) {
    def entry = catalogue()[code]
    def err = [code: code, message: msg ?: entry[2], retryable: retryable == null ? entry[1] : retryable]
    if (details) err.details = details
    return [status: entry[0], body: [error: err]]
}

// What kind of failure an exception is: status | timeout | unavailable | internal.
def classify(Object ex) {
    def kind = 'internal'
    def cause = ex
    def depth = 0
    while (cause instanceof Throwable && depth++ < 10) {
        def name = cause.getClass().getName()
        def msg = (cause.getMessage() ?: '').toLowerCase()
        if (cause.metaClass.respondsTo(cause, 'getStatusCode')) {
            return 'status'
        }
        if (name.contains('Timeout') || msg.contains('timed out') || msg.contains('timeout')) {
            return 'timeout'
        }
        if (name.endsWith('ConnectException') || name.endsWith('UnknownHostException') || name.endsWith('NoRouteToHostException') ||
                name.contains('SSL') || name.endsWith('ClosedChannelException') ||
                msg.contains('connection refused') || msg.contains('connection reset') || msg.contains('remotely closed')) {
            kind = 'unavailable'
        }
        cause = cause.getCause()
    }
    return kind
}

def describe(Object ex) {
    if (!(ex instanceof Throwable)) return ''
    def parts = []
    def cause = ex
    def depth = 0
    while (cause instanceof Throwable && depth++ < 5) {
        parts << cause.getClass().getName() + ': ' + (cause.getMessage() ?: '')
        cause = cause.getCause()
    }
    def s = parts.join(' <- ')
    return s.length() > 1000 ? s.substring(0, 1000) : s
}

// The message processing log ID: lets support find this call in message monitoring.
def correlationId(Message message) {
    def id = message.getHeaders().get('SAP_MessageProcessingLogID') ?: message.getProperty('SAP_MessageProcessingLogID')
    return id == null ? null : id.toString()
}

// ---------------------------------------------------------------- helpers

// OData V2 navigation property: {results:[...]}, a plain list, deferred or missing.
def results(Object nav) {
    if (nav instanceof List) return nav
    if (nav instanceof Map && nav.results instanceof List) return nav.results
    return []
}

// Drops null / empty-string entries; keeps booleans, numbers, lists and nested maps.
def prune(Map map) {
    def out = [:]
    map.each { k, v ->
        if (v != null && !(v instanceof CharSequence && !v.toString().trim())) {
            out[k] = v
        }
    }
    return out
}

def displayName(Map d) {
    return d.BusinessPartnerFullName ?: d.OrganizationBPName1 ?: [d.FirstName, d.LastName].findAll { it }.join(' ')
}

def categoryName(Object code) {
    return code == '1' ? 'person' : (code == '2' ? 'organization' : (code == '3' ? 'group' : null))
}

def text(Object value, String dflt) {
    return value == null ? dflt : value.toString()
}

def toInt(Object value, int dflt) {
    try {
        return value == null || !value.toString().trim() ? dflt : Integer.parseInt(value.toString().trim())
    } catch (NumberFormatException ignored) {
        return dflt
    }
}
