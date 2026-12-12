package supplierapi

import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonSlurper

/** Loads iFlow scripts straight from the Supplier_API bundle and builds test messages. */
class ScriptSupport {

    static final Map DEFAULT_CONFIG = [
        cfgSapAddress                   : 'https://s4.example.com:44300/',
        cfgServicePath                  : '/sap/opu/odata/sap/API_BUSINESS_PARTNER',
        cfgSapClient                    : '100',
        cfgDefaultGrouping              : 'BPAB',
        cfgSupplierRoles                : 'FLVN00, FLVN01',
        cfgDefaultCompanyCode           : '1710',
        cfgDefaultReconAccount          : '21100000',
        cfgDefaultCompanyPaymentTerms   : 'NT30',
        cfgDefaultPurchasingOrg         : '1710',
        cfgDefaultCurrency              : 'USD',
        cfgDefaultPurchasingPaymentTerms: '0001',
        cfgMaxPageSize                  : '100'
    ]

    static Script script(String name) {
        new GroovyShell(ScriptSupport.classLoader).parse(new File(System.getProperty('supplierApiScripts'), name))
    }

    static Message request(String method, String path, String query = '', Object body = null, Map config = DEFAULT_CONFIG) {
        def message = new Message()
        message.setHeader('CamelHttpMethod', method)
        message.setHeader('CamelHttpPath', path)
        message.setHeader('CamelHttpQuery', query)
        message.setBody(body)
        config.each { k, v -> message.setProperty(k, v) }
        message
    }

    static Message backendResponse(String operationDetail, int status, String body, Map properties = [:]) {
        def message = new Message()
        message.setHeader('CamelHttpResponseCode', status)
        message.setProperty('operationDetail', operationDetail)
        properties.each { k, v -> message.setProperty(k, v) }
        message.setBody(body)
        message
    }

    static Object json(Message message) {
        new JsonSlurper().parseText(message.getBody(String))
    }

    static String example(String name) {
        new File(System.getProperty('apiExamples'), name).getText('UTF-8')
    }

    static String fixture(String name) {
        ScriptSupport.getResourceAsStream('/odata/' + name).getText('UTF-8')
    }

    static Map queryParams(String query) {
        query.split('&').collectEntries { pair ->
            def kv = pair.split('=', 2)
            [(kv[0]): URLDecoder.decode(kv.length > 1 ? kv[1] : '', 'UTF-8')]
        }
    }
}
