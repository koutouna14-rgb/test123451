package de.pianoman911.playerculling.platformpaper.freecam;

import de.pianoman911.playerculling.core.freecam.FreecamView;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** What the network layer needs from the freecam manager: the view the cull thread of the player published. */
public interface FreecamAccess {

    PlayerCullingConfig.Freecam config();

    /** @return null if the player is not protected at all (other world, not tracked) */
    @Nullable FreecamView view(UUID player);
}
