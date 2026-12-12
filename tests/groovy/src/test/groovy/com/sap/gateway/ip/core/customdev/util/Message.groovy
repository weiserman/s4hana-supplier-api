package com.sap.gateway.ip.core.customdev.util

/**
 * Minimal stand-in for the Cloud Integration script API class, so iFlow scripts
 * can be compiled and run locally. Only what the scripts in this repo use.
 */
class Message {

    private Object payload
    private final Map<String, Object> headerMap = [:]
    private final Map<String, Object> propertyMap = [:]

    Object getBody() { payload }

    Object getBody(Class type) {
        if (payload == null) return null
        type == String ? payload.toString() : payload
    }

    void setBody(Object body) { payload = body }

    Map<String, Object> getHeaders() { headerMap }

    void setHeader(String name, Object value) { headerMap[name] = value }

    Map<String, Object> getProperties() { propertyMap }

    Object getProperty(String name) { propertyMap[name] }

    void setProperty(String name, Object value) { propertyMap[name] = value }
}
// Note for tests: getProperty(String) shadows Groovy's property access, so use
// message.getHeaders() / message.getProperty('x') explicitly, never message.headers.
