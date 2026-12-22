package moe.nekomc.resourcepack.pack;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PackUrlJoinTest {

    @Test
    void appendsGenerationAsQuery() {
        assertEquals("http://host/a.zip?v=3", PackPublisher.withVersion("http://host/a.zip", 3));
    }

    @Test
    void keepsExistingQuery() {
        assertEquals("http://host/a.zip?token=abc&v=2", PackPublisher.withVersion("http://host/a.zip?token=abc", 2));
    }

    @Test
    void blankUrlStaysBlank() {
        assertEquals("", PackPublisher.withVersion("   ", 1));
        assertEquals("", PackPublisher.withVersion(null, 9));
    }

    @Test
    void generationIsAtLeastOne() {
        assertEquals("http://host/a.zip?v=1", PackPublisher.withVersion("http://host/a.zip", 0));
    }

    @Test
    void keepsProxyPrefixAndRawQueryForDigestRoutes() {
        var channel = PackChannel.DEFAULT;
        assertEquals("https://example.org/proxy/packs/default/abc.zip?t=a%2Fb&n=2",
                channel.url("https://example.org/proxy/pack/merged.zip?t=a%2Fb&n=2", "/pack/merged.zip", "abc"));
        assertEquals("https://example.org/packs/default/abc.zip",
                channel.url("https://example.org", "/pack/merged.zip", "abc"));
        assertEquals("https://example.org/proxy/packs/default/abc.zip",
                channel.url("https://example.org/proxy/", "/custom", "abc"));
        assertEquals("", channel.url("", "/custom", "abc"));
    }
}
