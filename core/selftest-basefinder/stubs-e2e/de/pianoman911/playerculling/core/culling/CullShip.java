package de.pianoman911.playerculling.core.culling;
import de.pianoman911.playerculling.platformcommon.config.*;
public class CullShip { public final YamlConfigHolder<PlayerCullingConfig> config; public volatile boolean avail = true;
  public CullShip(PlayerCullingConfig c){ config = new YamlConfigHolder<>(c);} 
  public YamlConfigHolder<PlayerCullingConfig> getConfig(){return config;} public boolean isBaseFinderAvailable(){return avail;} }
