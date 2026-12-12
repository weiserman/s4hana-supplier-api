package supplierapi

import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import static supplierapi.ScriptSupport.*

/**
 * PATCH suppliers/{id}: the request is checked (processData), the supplier is read with the
 * token call, the differences become one $batch (prepareWrite), and the $batch answer is
 * mapped (MapResponse). The backend saves asynchronously, so the answer to a change is the
 * supplier just read with the operations applied, not a read behind the write.
 */
class UpdateSupplierSpec extends Specification {

    @Shared
    Script prepare = script('PrepareRequest.groovy')

    @Shared
    Script respond = script('MapResponse.groovy')

    static final String ROOT = 'https://s4.example.com:44300/sap/opu/odata/sap/API_BUSINESS_PARTNER'
    static final String ID = 'USSU-VN42K'

    // ------------------------------------------------------------ request check

    def "a change first reads the supplier and fetches the token with that call"() {
        when:
        def msg = prepare.processData(request('PATCH', 'suppliers/ussu-vn42k', '', example('update-supplier-request.json')))
        def query = queryParams(msg.getProperty('tokenQuery'))

        then:
        msg.getProperty('operation') == 'write'
        msg.getProperty('operationDetail') == 'update'
        msg.getProperty('supplierId') == ID
        msg.getProperty('tokenPath') == "A_BusinessPartner('${ID}')"
        query['sap-client'] == '100'
        query['$format'] == 'json'
        query['$expand'].contains('to_Supplier/to_SupplierCompany')
        query['$expand'].contains('to_BusinessPartnerAddress/to_PhoneNumber')
        msg.getProperty('odataPath') == '$batch'
        msg.getProperty('odataQuery') == 'sap-client=100'
        msg.getHeaders().CamelHttpUri == ROOT + "/A_BusinessPartner('${ID}')"
        msg.getHeaders().CamelHttpQuery == msg.getProperty('tokenQuery')
        msg.getHeaders().CamelHttpMethod == 'GET'
        msg.getHeaders()['x-csrf-token'] == 'Fetch'
        msg.getBody(String) == ''
        new JsonSlurper().parseText(msg.getProperty('updateRequest')).searchTerm == 'ACME'
    }

    def "a change reports every problem that can be seen without the supplier"() {
        given:
        def body = JsonOutput.toJson([
            id          : '4711',
            name        : '',
            nmae        : 'Typo',
            language    : 'English',
            roles       : 'FLVN01',
            address     : [city: null, country: 'Germany', zip: '69190'],
            taxNumbers  : [[type: 'DE0']],
            companyCodes: [[paymentTerms: 'NT30']],
            purchasingOrgs: [[purchasingOrg: '1710', currency: 'Dollar']]
        ])

        when:
        def msg = prepare.processData(request('PATCH', "suppliers/${ID}", '', body))
        def error = json(msg).error
        def byField = error.details.collectEntries { [(it.field): it.code] }

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == 400
        error.code == 'VALIDATION_FAILED'
        byField == [
            'id'                        : 'INVALID_VALUE',
            'name'                      : 'REQUIRED',
            'nmae'                      : 'UNKNOWN_FIELD',
            'language'                  : 'INVALID_FORMAT',
            'roles'                     : 'INVALID_VALUE',
            'address.city'              : 'REQUIRED',
            'address.country'           : 'INVALID_FORMAT',
            'address.zip'               : 'UNKNOWN_FIELD',
            'taxNumbers[0].number'      : 'REQUIRED',
            'companyCodes[0].companyCode': 'REQUIRED',
            'purchasingOrgs[0].currency': 'INVALID_FORMAT'
        ]
    }

    @Unroll
    def "a change with #situation is answered #status #code"() {
        given:
        def msg = request('PATCH', path, '', body)
        if (contentType) msg.setHeader('Content-Type', contentType)

        when:
        prepare.processData(msg)

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == status
        json(msg).error.code == code

        where:
        situation           | path                      | body                  | contentType | status | code
        'no body'           | 'suppliers/1'             | null                  | null        | 400    | 'INVALID_JSON'
        'a JSON list'       | 'suppliers/1'             | '[]'                  | null        | 400    | 'INVALID_JSON'
        'an XML body'       | 'suppliers/1'             | '<supplier/>'         | 'text/xml'  | 415    | 'UNSUPPORTED_MEDIA_TYPE'
        'an impossible id'  | 'suppliers/NOT-A-VALID-ID' | '{"searchTerm":"A"}' | null        | 400    | 'INVALID_ID'
        'no id'             | 'suppliers'               | '{"searchTerm":"A"}'  | null        | 405    | 'METHOD_NOT_ALLOWED'
    }

    // ------------------------------------------------------------ building the $batch

    def "a create still posts the deep insert after the token call"() {
        given:
        def msg = prepare.processData(request('POST', 'suppliers', '', example('create-supplier-minimal-request.json')))
        def deepInsert = msg.getProperty('backendBody')
        msg.setHeader('CamelHttpResponseCode', 200)
        msg.setBody('{"d":{"EntitySets":["A_BusinessPartner"]}}')

        when:
        prepare.prepareWrite(msg)

        then:
        msg.getBody(String) == deepInsert
        msg.getHeaders().CamelHttpUri == ROOT + '/A_BusinessPartner'
        msg.getHeaders().CamelHttpQuery == 'sap-client=100'
        msg.getHeaders().CamelHttpMethod == 'POST'
        msg.getHeaders().'Content-Type' == 'application/json'
        msg.getHeaders().Accept == 'application/json'
    }

    def "the change example becomes one changeset with only the differences"() {
        when:
        def msg = change(example('update-supplier-request.json'), current())
        def body = msg.getBody(String)
        def ops = operations(body)

        then: 'the call is a POST of a multipart batch'
        msg.getHeaders().CamelHttpUri == ROOT + '/$batch'
        msg.getHeaders().CamelHttpQuery == 'sap-client=100'
        msg.getHeaders().CamelHttpMethod == 'POST'
        msg.getHeaders().Accept == 'multipart/mixed'
        def boundary = msg.getHeaders().'Content-Type'.toString() - 'multipart/mixed; boundary='
        boundary.startsWith('batch_')
        body.startsWith('--' + boundary + '\r\n')
        body.endsWith('--' + boundary + '--\r\n')
        body.contains('Content-Type: multipart/mixed; boundary=changeset_')
        !body.replace('\r\n', '').contains('\n')

        and: 'one operation per entity that differs'
        ops*.line == [
            "PATCH A_BusinessPartner('${ID}')",
            "PATCH A_BusinessPartnerAddress(BusinessPartner='${ID}',AddressID='26512')",
            "PATCH A_AddressPhoneNumber(AddressID='26512',Person='',OrdinalNumber='1')",
            "PATCH A_SupplierCompany(Supplier='${ID}',CompanyCode='1710')"
        ]
        ops[0].json == [SearchTerm1: 'ACME']
        ops[1].json == [StreetName: 'Page Mill Road', HouseNumber: '1501']
        ops[2].json == [PhoneNumber: '+1 650 555 0199']
        ops[3].json == [PaymentTerms: 'NT60']

        and: 'no read behind the changeset: it would show the state before the save'
        !body.contains('GET ')

        and: 'the supplier as it will be stored is kept for the answer'
        new JsonSlurper().parseText(msg.getProperty('expectedSupplier')).d.SearchTerm1 == 'ACME'

        and: 'for support'
        msg.getProperty('preReadStatus') == '200'
        msg.getProperty('updateOperations').readLines().size() == 4
    }

    def "an organization the supplier does not have yet is added"() {
        when:
        def ops = operations(change(example('update-supplier-extend-request.json'), current()).getBody(String))

        then:
        ops*.line[0..1] == [
            "POST A_Supplier('${ID}')/to_SupplierCompany",
            "POST A_Supplier('${ID}')/to_SupplierPurchasingOrg"
        ]
        ops[0].json == [CompanyCode: '1010', ReconciliationAccount: '21100000', PaymentTerms: '0004']
        ops[1].json == [PurchasingOrganization: '1010', PurchaseOrderCurrency: 'EUR', PaymentTerms: '0004']
        ops.size() == 2
    }

    def "a new entry for the default organization gets the configured defaults"() {
        given:
        def cur = current()
        cur.d.to_Supplier.to_SupplierCompany.results = []
        cur.d.to_Supplier.to_SupplierPurchasingOrg.results = []

        when:
        def ops = operations(change('{"companyCodes":[{"companyCode":"1710"}],"purchasingOrgs":[{"purchasingOrg":"1710"}]}', cur).getBody(String))

        then:
        ops[0].json == [CompanyCode: '1710', ReconciliationAccount: '21100000', PaymentTerms: 'NT30']
        ops[1].json == [PurchasingOrganization: '1710', PurchaseOrderCurrency: 'USD', PaymentTerms: '0001']
    }

    def "a supplier that is read and sent back unchanged writes nothing"() {
        given: 'the answer of a read, as a caller gets it'
        def read = respond.processData(backendResponse('read', 200, JsonOutput.toJson(current()), [supplierId: ID]))

        when:
        def msg = change(read.getBody(String), current())
        def ops = operations(msg.getBody(String))

        then:
        ops*.line == ["GET A_BusinessPartner('${ID}')?\$expand=" + prepare.readExpand() + '&$format=json']
        !msg.getBody(String).contains('changeset_')
        msg.getProperty('updateOperations') == ''
        msg.getProperty('expectedSupplier') == null
    }

    def "account numbers with leading zeros and other letter case are not a change"() {
        given:
        def cur = current()
        cur.d.to_Supplier.to_SupplierCompany.results[0].ReconciliationAccount = '0021100000'

        when:
        def ops = operations(change(JsonOutput.toJson([
            searchTerm    : '',
            address       : [country: 'us', region: 'ca'],
            companyCodes  : [[companyCode: '1710', reconciliationAccount: '21100000']],
            purchasingOrgs: [[purchasingOrg: '1710', currency: 'usd']]
        ]), cur).getBody(String))

        then:
        ops.size() == 1
    }

    def "empty values clear a field, and an empty phone or e-mail removes the entry"() {
        when:
        def ops = operations(change('{"address":{"street":null,"houseNumber":"","phone":"","email":""}}', current()).getBody(String))

        then:
        ops*.line[0..2] == [
            "PATCH A_BusinessPartnerAddress(BusinessPartner='${ID}',AddressID='26512')",
            "DELETE A_AddressPhoneNumber(AddressID='26512',Person='',OrdinalNumber='1')",
            "DELETE A_AddressEmailAddress(AddressID='26512',Person='',OrdinalNumber='2')"
        ]
        ops[0].json == [StreetName: '', HouseNumber: '']
        ops[1].json == null
    }

    def "missing roles, tax numbers, phone and e-mail are added, existing tax numbers changed"() {
        given:
        def cur = current()
        cur.d.to_BusinessPartnerRole.results = [[BusinessPartner: ID, BusinessPartnerRole: 'FLVN00']]
        cur.d.to_BusinessPartnerTax = [results: [[BusinessPartner: ID, BPTaxType: 'US01', BPTaxNumber: '12-3456789']]]
        cur.d.to_BusinessPartnerAddress.results[0].to_PhoneNumber.results = []
        cur.d.to_BusinessPartnerAddress.results[0].to_EmailAddress.results = []

        when:
        def ops = operations(change(JsonOutput.toJson([
            roles     : ['flvn00', 'FLVN01'],
            address   : [phone: '+1 650 555 0111', email: 'ap@supplier42k.example'],
            taxNumbers: [[type: 'us01', number: '98-7654321'], [type: 'DE0', number: 'DE123456788']]
        ]), cur).getBody(String))

        then:
        ops*.line[0..4] == [
            "POST A_BusinessPartner('${ID}')/to_BusinessPartnerRole",
            "POST A_BusinessPartnerAddress(BusinessPartner='${ID}',AddressID='26512')/to_PhoneNumber",
            "POST A_BusinessPartnerAddress(BusinessPartner='${ID}',AddressID='26512')/to_EmailAddress",
            "PATCH A_BusinessPartnerTaxNumber(BusinessPartner='${ID}',BPTaxType='US01')",
            "POST A_BusinessPartner('${ID}')/to_BusinessPartnerTax"
        ]
        ops[0].json == [BusinessPartnerRole: 'FLVN01']
        ops[1].json == [PhoneNumber: '+1 650 555 0111', IsDefaultPhoneNumber: true]
        ops[2].json == [EmailAddress: 'ap@supplier42k.example', IsDefaultEmailAddress: true]
        ops[3].json == [BPTaxNumber: '98-7654321']
        ops[4].json == [BPTaxType: 'DE0', BPTaxNumber: 'DE123456788']
    }

    def "name fields that do not fit the category are ignored"() {
        given:
        def person = current()
        person.d.BusinessPartnerCategory = '1'
        person.d.FirstName = 'Ada'
        person.d.LastName = 'Lovelace'
        person.d.BusinessPartnerFullName = 'Ada Lovelace'

        expect:
        operations(change('{"name":"Ada Lovelace","name2":"x","lastName":"King"}', person).getBody(String))[0].json == [LastName: 'King']
        operations(change('{"firstName":"Ada","name":"Supplier 42K","name2":"Holding"}', current()).getBody(String))[0].json == [OrganizationBPName2: 'Holding']
    }

    def "the key and the ETag of an entity are taken from the read when it carries them"() {
        given:
        def cur = current()
        cur.d.__metadata = [uri : ROOT + "/A_BusinessPartner('${ID}')", etag: 'W/"SADL-020261212101500C~20261212101500"']
        cur.d.to_Supplier.to_SupplierCompany.results[0].__metadata =
                [uri: ROOT + "/A_SupplierCompany(Supplier='${ID}',CompanyCode='1710')", etag: 'W/"company-etag"']

        when:
        def ops = operations(change(example('update-supplier-request.json'), cur).getBody(String))

        then:
        ops[0].headers.'If-Match' == 'W/"SADL-020261212101500C~20261212101500"'
        ops[1].headers.'If-Match' == null
        ops[3].line == "PATCH A_SupplierCompany(Supplier='${ID}',CompanyCode='1710')"
        ops[3].headers.'If-Match' == 'W/"company-etag"'
    }

    @Unroll
    def "when the read before the change answers #status, nothing is changed and the answer is #code"() {
        given:
        def msg = prepare.processData(request('PATCH', "suppliers/${ID}", '', example('update-supplier-request.json')))
        msg.setHeader('CamelHttpResponseCode', status)
        msg.setBody(body)

        when:
        prepare.prepareWrite(msg)
        def ops = operations(msg.getBody(String))

        then: 'the batch only reads'
        ops.size() == 1
        ops[0].line.startsWith('GET ')

        when: 'whatever the batch then answers'
        msg.setHeader('CamelHttpResponseCode', 403)
        msg.setBody('CSRF token validation failed')
        respond.processData(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == answer
        json(msg).error.code == code

        where:
        status | body                                                                            | answer | code
        404    | '{"error":{"code":"/IWBEP/CM_MGW_RT/020","message":{"value":"Resource not found"}}}' | 404    | 'SUPPLIER_NOT_FOUND'
        401    | '<html>Logon failed</html>'                                                     | 502    | 'BACKEND_AUTHORIZATION_FAILED'
        503    | ''                                                                              | 503    | 'BACKEND_UNAVAILABLE'
        200    | '<html>not what was asked for</html>'                                           | 502    | 'BACKEND_ERROR'
    }

    def "a business partner that is not a supplier is not changed and answered 404"() {
        given:
        def cur = current()
        cur.d.Supplier = ''
        cur.d.remove('to_Supplier')

        when:
        def msg = change(example('update-supplier-request.json'), cur)

        then:
        operations(msg.getBody(String)).size() == 1

        when:
        answerBatch(msg, [], 200, JsonOutput.toJson(cur))

        then:
        msg.getHeaders().CamelHttpResponseCode == 404
        json(msg).error.code == 'SUPPLIER_NOT_FOUND'
    }

    // ------------------------------------------------------------ mapping the $batch answer

    def "a successful change answers 200 with the change applied to the supplier just read"() {
        given:
        def before = json(respond.processData(backendResponse('read', 200, JsonOutput.toJson(current()), [supplierId: ID])))
        def msg = change(example('update-supplier-request.json'), current())

        when:
        answerBatch(msg, [204, 204, 204, 204], 0, null)
        def supplier = json(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 200
        msg.getHeaders().'Content-Type' == 'application/json'
        !msg.getBody(String).contains('__metadata')

        and: 'what was sent'
        supplier.searchTerm == 'ACME'
        supplier.address.street == 'Page Mill Road'
        supplier.address.houseNumber == '1501'
        supplier.address.phone == '+1 650 555 0199'
        supplier.companyCodes.find { it.companyCode == '1710' }.paymentTerms == 'NT60'

        and: 'everything else as it was'
        supplier.id == ID
        supplier.name == before.name
        supplier.roles == before.roles
        supplier.address.city == before.address.city
        supplier.address.email == before.address.email
        supplier.taxNumbers == before.taxNumbers
        supplier.purchasingOrgs == before.purchasingOrgs
        supplier.companyCodes.find { it.companyCode == '1710' }.reconciliationAccount ==
                before.companyCodes.find { it.companyCode == '1710' }.reconciliationAccount
    }

    def "the answer shows added entries, removed contact data and the new full name"() {
        given:
        def msg = change(JsonOutput.toJson([
            name          : 'Supplier 42K Renamed',
            name2         : 'Holding',
            roles         : ['ZNEW01'],
            address       : [phone: '', email: 'ap@supplier42k.example'],
            taxNumbers    : [[type: 'DE0', number: 'DE123456788'], [type: 'US01', number: '98-7654321']],
            companyCodes  : [[companyCode: '1010', reconciliationAccount: '21100000', paymentTerms: '0004']],
            purchasingOrgs: [[purchasingOrg: '1010', currency: 'eur']]
        ]), current())

        when:
        answerBatch(msg, [204, 201, 204, 204, 201, 204, 201, 201], 0, null)
        def supplier = json(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 200
        supplier.name == 'Supplier 42K Renamed Holding'
        supplier.name2 == 'Holding'
        supplier.roles == ['FLVN00', 'FLVN01', 'ZNEW01']
        supplier.address.phone == null
        supplier.address.email == 'ap@supplier42k.example'
        supplier.taxNumbers == [[type: 'US01', number: '98-7654321'], [type: 'DE0', number: 'DE123456788']]
        supplier.companyCodes*.companyCode.contains('1010')
        supplier.companyCodes.find { it.companyCode == '1010' }.paymentTerms == '0004'
        supplier.purchasingOrgs.find { it.purchasingOrg == '1010' }.currency == 'EUR'
    }

    def "a first address, phone and tax number show in the answer of a supplier that had none"() {
        given:
        def cur = current()
        cur.d.to_BusinessPartnerAddress = [results: []]
        cur.d.remove('to_BusinessPartnerTax')

        when:
        def msg = change('{"address":{"city":"Reno","country":"us","phone":"+1 775 555 0100"},"taxNumbers":[{"type":"US01","number":"12-3456789"}]}', cur)
        answerBatch(msg, [201, 201], 0, null)
        def supplier = json(msg)

        then:
        supplier.address.city == 'Reno'
        supplier.address.country == 'US'
        supplier.address.phone == '+1 775 555 0100'
        supplier.taxNumbers == [[type: 'US01', number: '12-3456789']]
    }

    def "data the ERP system rejects is a 422 with its messages, in JSON or XML"() {
        given:
        def msg = change(example('update-supplier-extend-request.json'), current())

        when:
        answerBatch(msg, [[400, body]], 0, null)
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 422
        error.code == 'BACKEND_VALIDATION_FAILED'
        error.retryable == false
        error.details*.backendCode.contains('F2/163')
        error.details.find { it.backendCode == 'F2/163' }.message == 'Reconciliation account 99999999 is not defined in company code 1010'

        where:
        body << [
            '{"error":{"code":"F2/163","message":{"lang":"en","value":"Reconciliation account 99999999 is not defined in company code 1010"},' +
                    '"innererror":{"errordetails":[{"code":"F2/163","message":"Reconciliation account 99999999 is not defined in company code 1010","severity":"error"},' +
                    '{"code":"/IWBEP/CX_MGW_BUSI_EXCEPTION","message":"Business error","severity":"error"}]}}}',
            '<?xml version="1.0" encoding="utf-8"?><error xmlns="http://schemas.microsoft.com/ado/2007/08/dataservices/metadata"><code>F2/163</code>' +
                    '<message xml:lang="en">Reconciliation account 99999999 is not defined in company code 1010</message><innererror><errordetails>' +
                    '<errordetail><code>F2/163</code><message>Reconciliation account 99999999 is not defined in company code 1010</message><severity>error</severity></errordetail>' +
                    '</errordetails></innererror></error>'
        ]
    }

    @Unroll
    def "a changeset answered #status is #code (HTTP #answer)"() {
        given:
        def msg = change(example('update-supplier-request.json'), current())

        when:
        answerBatch(msg, [[status, '']], 0, null)

        then:
        msg.getHeaders().CamelHttpResponseCode == answer
        json(msg).error.code == code
        json(msg).error.retryable == retryable

        where:
        status | answer | code                           | retryable
        412    | 409    | 'CONFLICT'                     | true
        428    | 502    | 'BACKEND_ERROR'                | false
        403    | 502    | 'BACKEND_AUTHORIZATION_FAILED' | false
        400    | 502    | 'BACKEND_ERROR'                | false
    }

    @Unroll
    def "a batch call answered #status '#body' is #code"() {
        given:
        def msg = change(example('update-supplier-request.json'), current())
        msg.setHeader('CamelHttpResponseCode', status)
        msg.setBody(body)

        when:
        respond.processData(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == answer
        json(msg).error.code == code

        where:
        status | body                           | answer | code
        403    | 'CSRF token validation failed' | 502    | 'BACKEND_AUTHORIZATION_FAILED'
        202    | 'no batch at all'              | 502    | 'BACKEND_ERROR'
        202    | ''                             | 502    | 'BACKEND_ERROR'
        503    | ''                             | 503    | 'BACKEND_UNAVAILABLE'
    }

    def "a change that timed out can be sent again"() {
        when:
        def msg = respond.handleException(backendResponse('update', 0, '', [CamelExceptionCaught: new java.net.SocketTimeoutException('Read timed out')]))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 504
        error.code == 'BACKEND_TIMEOUT'
        error.retryable == true
        error.message.contains('again is safe')
    }

    // ------------------------------------------------------------ helpers

    /** The supplier as the backend returns it, with the keys a real read carries. */
    private static Map current() {
        def cur = new JsonSlurper().parseText(fixture('bp-read.json'))
        def address = cur.d.to_BusinessPartnerAddress.results[0]
        address.to_PhoneNumber.results.eachWithIndex { p, i -> p.AddressID = '26512'; p.Person = ''; p.OrdinalNumber = (i + 1).toString() }
        address.to_EmailAddress.results.eachWithIndex { e, i -> e.AddressID = '26512'; e.Person = ''; e.OrdinalNumber = (i + 1).toString() }
        cur
    }

    /** PATCH request through both steps before the write call. */
    private Message change(String body, Map current) {
        def msg = prepare.processData(request('PATCH', "suppliers/${ID}", '', body))
        assert msg.getProperty('operation') == 'write': msg.getBody(String)
        msg.setHeader('CamelHttpResponseCode', 200)
        msg.setHeader('x-csrf-token', 'token-from-backend')
        msg.setBody(JsonOutput.toJson(current))
        prepare.prepareWrite(msg)
    }

    /** Lets the backend answer the batch and maps that answer. changes: status or [status, body] per changeset answer; readBody: the answer of a read in the batch, if it has one. */
    private Message answerBatch(Message msg, List changes, int readStatus, String readBody) {
        def nl = '\r\n'
        def sb = new StringBuilder()
        if (changes) {
            sb << '--B1' << nl << 'Content-Type: multipart/mixed; boundary=C1' << nl << 'Content-Length: 999' << nl << nl
            def allOk = changes.every { (it instanceof List ? it[0] : it) < 400 }
            changes.each { c ->
                def status = c instanceof List ? c[0] : c
                def body = c instanceof List ? c[1] : ''
                // A failed changeset is answered by one part without the changeset wrapper.
                if (allOk) sb << '--C1' << nl
                sb << 'Content-Type: application/http' << nl << 'Content-Length: 99' << nl << 'content-transfer-encoding: binary' << nl << nl
                sb << 'HTTP/1.1 ' << status << ' Status' << nl
                sb << 'Content-Type: ' << (body.startsWith('<') ? 'application/xml' : 'application/json') << nl
                sb << 'Content-Length: ' << body.length() << nl << 'dataserviceversion: 2.0' << nl << nl
                sb << body << nl
            }
            if (allOk) sb << '--C1--' << nl
            sb << nl
        }
        if (readBody != null) {
            sb << '--B1' << nl << 'Content-Type: application/http' << nl << 'Content-Length: 99' << nl << 'content-transfer-encoding: binary' << nl << nl
            sb << 'HTTP/1.1 ' << readStatus << ' OK' << nl << 'Content-Type: application/json' << nl << 'dataserviceversion: 2.0' << nl << nl
            sb << readBody << nl
        }
        sb << '--B1--' << nl
        msg.setHeader('CamelHttpResponseCode', 202)
        msg.setHeader('Content-Type', 'multipart/mixed; boundary=B1')
        msg.setBody(sb.toString())
        respond.processData(msg)
    }

    /** The operations of a batch request: [line: 'PATCH path', headers: [...], json: body or null]. */
    private static List<Map> operations(String batch) {
        def ops = []
        def lines = batch.split('\r\n', -1) as List
        def i = 0
        while (i < lines.size()) {
            def m = (lines[i] =~ /^(GET|POST|PATCH|DELETE) (.+) HTTP\/1\.1$/)
            if (!m.find()) {
                i++
                continue
            }
            def op = [line: m.group(1) + ' ' + m.group(2), headers: [:], json: null]
            i++
            while (i < lines.size() && lines[i]) {
                def kv = lines[i].split(': ', 2)
                op.headers[kv[0]] = kv[1]
                i++
            }
            i++
            if (i < lines.size() && lines[i].startsWith('{')) op.json = new JsonSlurper().parseText(lines[i])
            ops << op
        }
        ops
    }
}
