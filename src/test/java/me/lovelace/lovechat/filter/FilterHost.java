package me.lovelace.lovechat.filter;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.bukkit.plugin.java.JavaPlugin;
import org.mockbukkit.mockbukkit.MockBukkit;

/** A mock host plugin with the filter's commands declared, standing in for LoveChat (which needs LoveCore and netty). */
public class FilterHost extends JavaPlugin {

    private FilterModule filter;

    @Override
    public void onEnable() {
        filter = new FilterModule(this);
        filter.enable();
    }

    @Override
    public void onDisable() {
        if (filter != null) filter.disable();
    }

    public static FilterModule load() {
        String description = """
                name: Lovechat
                version: "3.0"
                main: me.lovelace.lovechat.filter.FilterHost
                commands:
                  lcf:
                    aliases: [lovechatfilter]
                  grammar:
                    aliases: [грамматика]
                  lovechatfilteradmin:
                    permission-message: ""
                """;
        return MockBukkit.loadWith(FilterHost.class, new ByteArrayInputStream(description.getBytes(StandardCharsets.UTF_8))).filter;
    }
}
