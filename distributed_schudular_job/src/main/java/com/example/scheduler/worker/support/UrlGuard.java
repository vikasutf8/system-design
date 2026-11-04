package com.example.scheduler.worker.support;

import com.example.scheduler.common.config.SchedulerProperties;
import com.example.scheduler.common.exception.JobExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

@Component
public class UrlGuard {

    private static final Logger log = LoggerFactory.getLogger(UrlGuard.class);

    private final SchedulerProperties properties;

    public UrlGuard(SchedulerProperties properties) {
        this.properties = properties;
    }

    public URI validate(String rawUrl) throws JobExecutionException {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException error) {
            throw new JobExecutionException("Invalid URL", false, "InvalidUrl");
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new JobExecutionException("Only http and https URLs are allowed", false, "InvalidScheme");
        }
        if (uri.getUserInfo() != null) {
            throw new JobExecutionException("URL credentials are not allowed", false, "UrlCredentials");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new JobExecutionException("URL host is required", false, "MissingHost");
        }

        if (properties.security().allowPrivateNetworks()) {
            return uri;
        }

        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (isForbidden(address)) {
                    log.warn("event=ssrf.blocked host={} address={}", uri.getHost(), address.getHostAddress());
                    throw new JobExecutionException(
                            "URL resolves to a private or reserved address", false, "SsrfBlocked");
                }
            }
        } catch (UnknownHostException error) {
            throw new JobExecutionException(
                    "Cannot resolve URL host", error, true, "UnknownHost");
        }

        return uri;
    }

    private boolean isForbidden(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        String literal = address.getHostAddress().toLowerCase();
        return literal.startsWith("fc") || literal.startsWith("fd");
    }
}
