package io.streamrs;

import java.net.URI;
import okhttp3.HttpUrl;

final class FixtureEndpoint
{
    private FixtureEndpoint()
    {
    }

    static boolean isLoopback(URI uri)
    {
        String host = uri.getHost();
        return "127.0.0.1".equals(host) || "[::1]".equals(host);
    }

    static URI parse(String text)
    {
        if (!text.regionMatches(true, 0, "http://", 0, 7))
        {
            return Wire.endpoint(text);
        }
        URI uri = URI.create(text);
        String host = uri.getHost();
        Wire.require(isLoopback(uri), "HTTP requires a literal loopback address");
        Wire.require(uri.getRawUserInfo() == null && uri.getRawFragment() == null && Wire.bytes(text).length <= 2048
            && (uri.getPort() == -1 || uri.getPort() > 0 && uri.getPort() <= 65535), "Invalid loopback URL");
        String port = uri.getPort() == -1 || uri.getPort() == 80 ? "" : ":" + uri.getPort();
        String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        URI canonical = URI.create("http://" + host + port + path + query);
        HttpUrl parsed = HttpUrl.parse(canonical.toASCIIString());
        Wire.require(parsed != null && canonical.toASCIIString().equals(parsed.toString()),
            "URL changes during HTTP normalization");
        return canonical;
    }
}
