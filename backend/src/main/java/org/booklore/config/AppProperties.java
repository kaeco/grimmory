package org.booklore.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "app")
@Getter
@Setter
public class AppProperties {
    private String pathConfig;
    private String bookdropFolder;
    private String version;
    private RemoteAuth remoteAuth;
    private OutboundRequests outbound;
    private OIDC oidc;
    private Whispersync whispersync = new Whispersync();

    /**
     * Type of disk storage where library files are stored.
     * Defaults to LOCAL. Set to NETWORK if using NFS, SMB/CIFS, or other network-mounted storage.
     * Some features like file move/reorganization are disabled on network storage due to
     * unreliable atomic operations that can cause data corruption or loss.
     */
    private String diskType = "LOCAL";

    public boolean isLocalStorage() {
        return "LOCAL".equalsIgnoreCase(diskType);
    }

    @Getter
    @Setter
    public static class RemoteAuth {
        private boolean enabled;
        private boolean createNewUsers;
        private String headerName;
        private String headerUser;
        private String headerEmail;
        private String headerGroups;
        private String adminGroup;
        private String groupsDelimiter = "\\s+";  // Default to whitespace for backward compatibility
    }

    @Getter
    @Setter
    public static class OutboundRequests {
        private int connectTimeout = 15;
        private int readTimeout = 15;
        private List<String> restrictedRanges = List.of();
    }

    /**
     * Optional link to an open-whispersync service, which keeps a Kobo reading position and an
     * Audiobookshelf listening position in step. Off unless enabled.
     */
    @Getter
    @Setter
    public static class Whispersync {
        private boolean enabled = false;
        private String url = "";
        /** The one Grimmory user whose Kobo position is synced with Audiobookshelf. */
        private String username = "";
        private int timeoutMs = 4000;
    }

    @Getter
    @Setter
    public static class OIDC {
        private Boolean forceDisable = false;
        private Boolean allowUnsafeHosts = false;
    }
}
