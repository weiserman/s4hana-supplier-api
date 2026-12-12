package supplierapi

import groovy.json.JsonSlurper
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import static supplierapi.ScriptSupport.*

class PrepareRequestSpec extends Specification {

    @Shared
    Script script = script('PrepareRequest.groovy')

    static final String ROOT = 'https://s4.example.com:44300/sap/opu/odata/sap/API_BUSINESS_PARTNER'

    def "read builds a key read with the supplier expands"() {
        when:
        def msg = script.processData(request('GET', 'suppliers/ussu-vn42k'))
        def query = queryParams(msg.getProperty('odataQuery'))

        then:
        msg.getProperty('operation') == 'query'
        msg.getProperty('operationDetail') == 'read'
        msg.getProperty('odataPath') == "A_BusinessPartner('USSU-VN42K')"
        msg.getHeaders().CamelHttpUri == ROOT + "/A_BusinessPartner('USSU-VN42K')"
        msg.getHeaders().CamelHttpPath == ''
        msg.getHeaders().CamelHttpMethod == 'GET'
        query['sap-client'] == '100'
        query['$format'] == 'json'
        query['$expand'].contains('to_Supplier/to_SupplierCompany')
        query['$expand'].contains('to_Supplier/to_SupplierPurchasingOrg')
    }

    @Unroll
    def "read rejects id '#id'"() {
        when:
        def msg = script.processData(request('GET', "suppliers/${id}"))

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == 400
        json(msg).error.code == 'INVALID_ID'

        where:
        id << ["X')%20or%20('1'%20eq%20'1", 'TOOLONGSUPPLIERID', 'A%27B']
    }

    def "search always restricts to suppliers and pages with defaults"() {
        when:
        def msg = script.processData(request('GET', '/suppliers/'))
        def query = queryParams(msg.getProperty('odataQuery'))

        then:
        msg.getProperty('operationDetail') == 'search'
        msg.getProperty('odataPath') == 'A_BusinessPartner'
        query['$filter'] == "Supplier ne ''"
        query['$top'] == '20'
        query['$skip'] == '0'
        query['$inlinecount'] == 'allpages'
        msg.getProperty('pageTop') == '20'
        msg.getHeaders().CamelHttpQuery == msg.getProperty('odataQuery')
    }

    def "search maps filters and escapes quotes"() {
        when:
        def msg = script.processData(request('GET', 'suppliers',
                'name=O%27Brien%20Ltd&searchTerm=acme&category=organization&top=5&skip=10'))
        def query = queryParams(msg.getProperty('odataQuery'))

        then:
        query['$filter'] == "Supplier ne '' and substringof('O''Brien Ltd',BusinessPartnerFullName)" +
                " and substringof('ACME',SearchTerm1) and BusinessPartnerCategory eq '2'"
        query['$top'] == '5'
        query['$skip'] == '10'
        !msg.getProperty('odataQuery').contains(' ')
        !msg.getProperty('odataQuery').contains("'")
    }

    def "search rejects unknown parameters and bad paging"() {
        when:
        def msg = script.processData(request('GET', 'suppliers', 'country=US&top=500&category=robot'))
        def error = json(msg).error

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == 400
        error.code == 'INVALID_QUERY'
        error.details*.field.sort() == ['category', 'country', 'top']
    }

    def "create maps the canonical example to a BP deep insert"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', example('create-supplier-request.json')))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))

        then:
        msg.getProperty('operation') == 'write'
        msg.getBody(String) == ''
        msg.getHeaders().CamelHttpUri == ROOT + '/'
        msg.getHeaders()['x-csrf-token'] == 'Fetch'
        msg.getProperty('odataPath') == 'A_BusinessPartner'
        msg.getProperty('tokenPath') == ''
        msg.getProperty('tokenQuery') == 'sap-client=100'
        msg.getProperty('odataQuery') == 'sap-client=100'

        bp.BusinessPartnerCategory == '2'
        bp.BusinessPartnerGrouping == 'BPAB'
        bp.OrganizationBPName1 == 'Acme Industrial Supplies Inc.'
        bp.SearchTerm1 == 'ZTEST'
        bp.to_BusinessPartnerRole*.BusinessPartnerRole == ['FLVN00', 'FLVN01']

        bp.to_BusinessPartnerAddress.size() == 1
        bp.to_BusinessPartnerAddress[0].Country == 'US'
        bp.to_BusinessPartnerAddress[0].CityName == 'Palo Alto'
        bp.to_BusinessPartnerAddress[0].to_EmailAddress[0].EmailAddress == 'ap@acme-industrial.example'
        bp.to_BusinessPartnerAddress[0].to_PhoneNumber[0].IsDefaultPhoneNumber == true

        bp.OrganizationBPName2 == 'Western Region'
        bp.to_Supplier.to_SupplierCompany == [[CompanyCode: '1710', ReconciliationAccount: '21100000', PaymentTerms: '0004', PaymentMethodsList: 'CDPT']]
        bp.to_Supplier.to_SupplierPurchasingOrg == [[PurchasingOrganization: '1710', PurchaseOrderCurrency: 'USD', PaymentTerms: '0004',
                                                     IncotermsClassification: 'EXW', IncotermsLocation1: 'Palo Alto']]
    }

    @Unroll
    def "example #file maps to roles #roles, company codes #companies, purchasing orgs #porgs"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', example(file)))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))
        def supplier = bp.to_Supplier ?: [:]

        then:
        msg.getProperty('operation') == 'write'
        bp.to_BusinessPartnerRole*.BusinessPartnerRole == roles
        (supplier.to_SupplierCompany ?: [])*.CompanyCode == companies
        (supplier.to_SupplierPurchasingOrg ?: [])*.PurchasingOrganization == porgs

        where:
        file                                      | roles                | companies | porgs
        'create-supplier-minimal-request.json'    | ['FLVN00', 'FLVN01'] | ['1710']  | ['1710']
        'create-supplier-request.json'            | ['FLVN00', 'FLVN01'] | ['1710']  | ['1710']
        'create-supplier-fi-vendor-request.json'  | ['FLVN00']           | ['1710']  | []
        'create-supplier-purchasing-request.json' | ['FLVN01']           | []        | ['1710']
        'create-supplier-germany-request.json'    | ['FLVN00', 'FLVN01'] | ['1010']  | ['1010']
    }

    def "the non-default organization example is sent without configured defaults"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', example('create-supplier-germany-request.json')))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))

        then:
        bp.CorrespondenceLanguage == 'DE'
        bp.to_BusinessPartnerTax == [[BPTaxType: 'DE0', BPTaxNumber: 'DE123456788']]
        bp.to_Supplier.to_SupplierCompany == [[CompanyCode: '1010', ReconciliationAccount: '21100000', PaymentTerms: '0004']]
        bp.to_Supplier.to_SupplierPurchasingOrg == [[PurchasingOrganization: '1010', PurchaseOrderCurrency: 'EUR', PaymentTerms: '0004']]
    }

    def "create applies configured defaults when org data is omitted"() {
        given:
        def body = '{"name":"Minimal Supplier","address":{"country":"de","city":"Walldorf"}}'

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))

        then:
        bp.to_BusinessPartnerAddress[0].Country == 'DE'
        bp.to_Supplier.to_SupplierCompany == [[CompanyCode: '1710', ReconciliationAccount: '21100000', PaymentTerms: 'NT30']]
        bp.to_Supplier.to_SupplierPurchasingOrg == [[PurchasingOrganization: '1710', PurchaseOrderCurrency: 'USD', PaymentTerms: '0001']]
        !bp.containsKey('to_BusinessPartnerTax')
    }

    def "create does not default accounts for a non-default company code, and [] opts out"() {
        given:
        def body = '''{"name":"Other Org Supplier","address":{"country":"DE","city":"Walldorf"},
                       "companyCodes":[{"companyCode":"1010","reconciliationAccount":"21100000"}],
                       "purchasingOrgs":[]}'''

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))

        then:
        bp.to_Supplier.to_SupplierCompany == [[CompanyCode: '1010', ReconciliationAccount: '21100000']]
        !bp.to_Supplier.containsKey('to_SupplierPurchasingOrg')
    }

    def "create uses the roles of the request instead of the configured ones"() {
        given:
        def body = '''{"name":"Purchasing Only Supplier","address":{"country":"DE","city":"Walldorf"},
                       "roles":[" flvn01 ","FLVN01","BBP000"]}'''

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))

        then:
        msg.getProperty('operation') == 'write'
        bp.to_BusinessPartnerRole*.BusinessPartnerRole == ['FLVN01', 'BBP000']
    }

    @Unroll
    def "create rejects roles #roles"() {
        given:
        def body = '{"name":"Bad Roles Supplier","address":{"country":"DE","city":"Walldorf"},"roles":' + roles + '}'

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def error = json(msg).error

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == 400
        error.code == 'VALIDATION_FAILED'
        error.details*.field == ['roles']
        msg.getProperty('backendBody') == null

        where:
        roles << ['[]', '"FLVN00"', '[""]', '["TOOLONG1"]', '[1]', '["FL VN"]']
    }

    def "create maps a person"() {
        given:
        def body = '{"category":"person","firstName":"Ada","lastName":"Lovelace","address":{"country":"GB","city":"London"}}'

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def bp = new JsonSlurper().parseText(msg.getProperty('backendBody'))

        then:
        bp.BusinessPartnerCategory == '1'
        bp.FirstName == 'Ada'
        bp.LastName == 'Lovelace'
        !bp.containsKey('OrganizationBPName1')
    }

    def "create reports all validation problems at once"() {
        given:
        def body = '{"address":{"country":"USA"},"companyCodes":[{}],"taxNumbers":"x"}'

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def error = json(msg).error

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == 400
        error.code == 'VALIDATION_FAILED'
        error.details*.field.containsAll(['name', 'address.country', 'address.city', 'companyCodes[0].companyCode', 'taxNumbers'])
        msg.getProperty('backendBody') == null
    }

    def "create rejects a non-JSON body"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', '$top=5'))

        then:
        json(msg).error.code == 'INVALID_JSON'
        msg.getHeaders().CamelHttpResponseCode == 400
    }

    @Unroll
    def "#method #path is rejected with #status"() {
        when:
        def msg = script.processData(request(method, path))

        then:
        msg.getProperty('operation') == 'reject'
        msg.getHeaders().CamelHttpResponseCode == status
        json(msg).error.code == code

        where:
        method   | path                  | status | code
        'GET'    | ''                    | 404    | 'RESOURCE_NOT_FOUND'
        'GET'    | 'A_BusinessPartner'   | 404    | 'RESOURCE_NOT_FOUND'
        'GET'    | 'suppliers/1/bank'    | 404    | 'RESOURCE_NOT_FOUND'
        'DELETE' | 'suppliers'           | 405    | 'METHOD_NOT_ALLOWED'
        'POST'   | 'suppliers/100000'    | 405    | 'METHOD_NOT_ALLOWED'
    }

    def "no sap-client parameter is sent when none is configured"() {
        when:
        def msg = script.processData(request('GET', 'suppliers/100000', '', null, DEFAULT_CONFIG + [cfgSapClient: '']))

        then:
        !msg.getProperty('odataQuery').contains('sap-client')
    }

    // ------------------------------------------------------------ error format

    def "every validation problem names the field, a reason code and what to do"() {
        given:
        def body = '{"name":"","language":"ENG","address":{"country":"USA","city":"Walldorf"},' +
                '"purchasingOrgs":[{"purchasingOrg":"1710","currency":"DOLLAR"}]}'

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def error = json(msg).error
        def byField = error.details.collectEntries { [(it.field): it] }

        then:
        error.code == 'VALIDATION_FAILED'
        error.retryable == false
        error.details.every { it.field && it.code && it.message }
        byField['name'].code == 'REQUIRED'
        byField['language'].code == 'INVALID_FORMAT'
        byField['address.country'].code == 'INVALID_FORMAT'
        byField['address.country'].message.contains('US or DE')
        byField['purchasingOrgs[0].currency'].code == 'INVALID_FORMAT'
    }

    def "a misspelled field is reported instead of being ignored"() {
        given:
        def body = '{"name":"Typo Supplier","adress":{"country":"DE","city":"Walldorf"},' +
                '"companyCodes":[{"companyCode":"1010","reconAccount":"21100000"}]}'

        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def byField = json(msg).error.details.collectEntries { [(it.field): it.code] }

        then:
        msg.getHeaders().CamelHttpResponseCode == 400
        byField == ['adress': 'UNKNOWN_FIELD', 'address': 'REQUIRED', 'companyCodes[0].reconAccount': 'UNKNOWN_FIELD']
        msg.getProperty('backendBody') == null
    }

    def "a supplier as returned by a read can be sent to create"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', example('supplier-response.json')))

        then:
        msg.getProperty('operation') == 'write'
    }

    @Unroll
    def "wrong types are reported, not crashed on: #body"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 400
        error.code == 'VALIDATION_FAILED'
        error.details.find { it.field == field }.code == 'INVALID_TYPE'

        where:
        body                                                              | field
        '{"name":{"a":1},"address":{"country":"DE","city":"Walldorf"}}'   | 'name'
        '{"name":"X","address":"Walldorf"}'                               | 'address'
        '{"name":"X","address":{"country":"DE","city":["Walldorf"]}}'     | 'address.city'
        '{"name":"X","address":{"country":"DE","city":"W"},"companyCodes":"1710"}' | 'companyCodes'
    }

    @Unroll
    def "an empty or non-object body '#body' explains what to send"() {
        when:
        def msg = script.processData(request('POST', 'suppliers', '', body))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 400
        error.code == 'INVALID_JSON'
        error.message.contains(hint)

        where:
        body      | hint
        null      | 'is empty'
        '   '     | 'is empty'
        '[1,2]'   | 'not valid JSON'
        '{"name"' | 'not valid JSON'
    }

    @Unroll
    def "POST with Content-Type '#contentType' is #outcome"() {
        given:
        def msg = request('POST', 'suppliers', '', example('create-supplier-minimal-request.json'))
        if (contentType != null) msg.setHeader('Content-Type', contentType)

        when:
        script.processData(msg)

        then:
        msg.getProperty('operation') == operation
        operation == 'write' || (msg.getHeaders().CamelHttpResponseCode == 415 && json(msg).error.code == 'UNSUPPORTED_MEDIA_TYPE')

        where:
        contentType                       | operation | outcome
        null                              | 'write'   | 'accepted'
        'application/json'                | 'write'   | 'accepted'
        'application/json; charset=UTF-8' | 'write'   | 'accepted'
        'application/merge-patch+json'    | 'write'   | 'accepted'
        'text/xml'                        | 'reject'  | 'rejected'
        'application/x-www-form-urlencoded' | 'reject' | 'rejected'
    }

    @Unroll
    def "#method #path answers 405 with Allow: #allow"() {
        when:
        def msg = script.processData(request(method, path))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 405
        msg.getHeaders().Allow == allow
        error.code == 'METHOD_NOT_ALLOWED'
        error.message.contains(allow)

        where:
        method   | path          | allow
        'DELETE' | 'suppliers'   | 'GET, POST'
        'PATCH'  | 'suppliers'   | 'GET, POST'
        'POST'   | 'suppliers/1' | 'GET, PATCH'
        'DELETE' | 'suppliers/1' | 'GET, PATCH'
    }

    def "search problems carry reason codes and list the supported parameters"() {
        when:
        def msg = script.processData(request('GET', 'suppliers', 'country=US&top=abc&skip=-1&category=company'))
        def byField = json(msg).error.details.collectEntries { [(it.field): it] }

        then:
        byField['country'].code == 'UNKNOWN_PARAMETER'
        byField['country'].message.contains('searchTerm')
        byField['top'].code == 'INVALID_FORMAT'
        byField['skip'].code == 'OUT_OF_RANGE'
        byField['category'].code == 'INVALID_VALUE'
    }

    def "a rejected call carries the correlation id in body and header and a monitoring status"() {
        given:
        def msg = request('GET', 'suppliers/not valid!')
        msg.setHeader('SAP_MessageProcessingLogID', 'AGdaMPLid123')

        when:
        script.processData(msg)

        then:
        json(msg).error.correlationId == 'AGdaMPLid123'
        msg.getHeaders().'X-Correlation-ID' == 'AGdaMPLid123'
        msg.getProperty('SAP_MessageProcessingLogCustomStatus') == 'INVALID_ID'
    }

    def "an accepted call passes the correlation id and the supplier id on"() {
        given:
        def msg = request('GET', 'suppliers/ussu-vn42k')
        msg.setHeader('SAP_MessageProcessingLogID', 'AGdaMPLid123')

        when:
        script.processData(msg)

        then:
        msg.getHeaders().'X-Correlation-ID' == 'AGdaMPLid123'
        msg.getProperty('supplierId') == 'USSU-VN42K'
    }

    def "without a message processing log id no correlation id is invented"() {
        when:
        def msg = script.processData(request('GET', 'unknown'))

        then:
        !json(msg).error.containsKey('correlationId')
        !msg.getHeaders().containsKey('X-Correlation-ID')
    }
}
