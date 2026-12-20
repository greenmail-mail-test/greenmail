/*
 * Copyright (c) 2014 Wael Chatila / Icegreen Technologies. All Rights Reserved.
 * This software is released under the Apache license 2.0
 */
package com.icegreen.greenmail.util;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.cert.X509Certificate;


/**
 * DummyTrustManager - NOT SECURE
 */
public class DummyTrustManager extends X509ExtendedTrustManager {

    @Override
    public void checkClientTrusted(X509Certificate[] cert, String authType) {
        // everything is trusted
    }

    @Override
    public void checkServerTrusted(X509Certificate[] cert, String authType) {
        // everything is trusted
    }

    @Override
    public void checkClientTrusted(X509Certificate[] cert, String authType, Socket socket) {
        // everything is trusted
    }

    @Override
    public void checkServerTrusted(X509Certificate[] cert, String authType, Socket socket) {
        // everything is trusted
    }

    @Override
    public void checkClientTrusted(X509Certificate[] cert, String authType, SSLEngine engine) {
        // everything is trusted
    }

    @Override
    public void checkServerTrusted(X509Certificate[] cert, String authType, SSLEngine engine) {
        // everything is trusted
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}