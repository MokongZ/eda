package com.eda.config;

import com.eda.product.ConnectorProfiles.Profile;
import com.eda.product.ConnectorProfiles.UseGrant;
import org.springframework.boot.context.properties.ConfigurationProperties;
import java.util.List;

/** Trusted deployment config (not client DTO). Only predefined reference connector profiles. */
@ConfigurationProperties(prefix="eda.platform-v2.registry")
public record PlatformRegistryProperties(List<Profile> profiles,List<UseGrant> profileGrants){
    public PlatformRegistryProperties{
        profiles=profiles==null?List.of():List.copyOf(profiles);
        profileGrants=profileGrants==null?List.of():List.copyOf(profileGrants);
    }
}
