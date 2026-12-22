package com.wasteofplastic.invswitcher;


import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;

import com.wasteofplastic.invswitcher.commands.admin.AdminMoneyCommand;
import com.wasteofplastic.invswitcher.commands.user.BalanceCommand;
import com.wasteofplastic.invswitcher.commands.user.PayCommand;
import com.wasteofplastic.invswitcher.economy.InvEconomy;
import com.wasteofplastic.invswitcher.listeners.PlayerListener;

import net.milkbowl.vault.economy.Economy;
import world.bentobox.bentobox.api.addons.Addon;
import world.bentobox.bentobox.api.configuration.Config;
import world.bentobox.bentobox.database.DatabaseSetup.DatabaseType;
import world.bentobox.bentobox.hooks.VaultHook;

/**
 * Inventory switcher for worlds. Switches advancements too.
 *
 * @author tastybento
 *
 */
public class InvSwitcher extends Addon {

    public static final String INHERIT_GROUP = "@inherit";

    private Store store;

    private Settings settings;

    private final Config<Settings> config = new Config<>(this, Settings.class);

    private Set<World> worlds = new HashSet<>();

    private InvEconomy economy;

    private final Map<Pattern, String> worldGroups = new LinkedHashMap<>();

    @Override
    public void onLoad() {
        // Save default config.yml
        this.saveDefaultConfig();
        // Load the plugin's config
        this.loadSettings();
        // Register the economy here, while BentoBox enables at STARTUP: every plugin that caches its
        // Vault provider in its own onEnable (sBank, CrazyAuctions, EssentialsX's layer...) enables
        // after this point. onEnable runs on the first server tick, which is too late for them.
        if (getSettings() != null && getSettings().isMoney() && Bukkit.getPluginManager().getPlugin("Vault") != null) {
            registerEconomyProvider();
        }
    }

    /**
     * @param worldName - world name
     * @return the modality key this world is grouped into by world-groups, or null if none
     */
    public String getWorldGroup(String worldName) {
        for (Map.Entry<Pattern, String> rule : worldGroups.entrySet()) {
            if (rule.getKey().matcher(worldName).matches()) {
                return rule.getValue();
            }
        }
        return null;
    }

    /**
     * @param worldName - world name
     * @return true if this world is configured to inherit the player's current storage key
     */
    public boolean isInheritWorld(String worldName) {
        return worldName != null && INHERIT_GROUP.equalsIgnoreCase(getWorldGroup(worldName));
    }

    /**
     * Resolves the hooked worlds from the settings: configured worlds, their nethers and ends, and every
     * world matched by a world-group rule. Updates the set in place so that holders of it see changes.
     * @return false if no world could be hooked
     */
    private boolean resolveWorlds() {
        Set<World> found = getSettings().getWorlds()
                .stream()
                .map(String::toLowerCase)
                .map(Bukkit::getWorld)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (found.isEmpty()) {
            return false;
        }
        // Add nethers and ends
        Set<World> netherEnds = new HashSet<>();
        log("Hooking into the following worlds:");
        found.forEach(w -> {
            log(w.getName());
            World nether = Bukkit.getWorld(w.getName() + "_nether");
            if (nether != null) {
                netherEnds.add(nether);
                log(nether.getName());
            }
            World end = Bukkit.getWorld(w.getName() + "_the_end");
            if (end != null) {
                netherEnds.add(end);
                log(end.getName());
            }
        });
        found.addAll(netherEnds);
        // Worlds of a modality that are not named after it (Slimefun dimensions and so on)
        Bukkit.getWorlds().stream().filter(w -> getWorldGroup(w.getName()) != null).forEach(w -> {
            log(w.getName() + " -> " + getWorldGroup(w.getName()));
            found.add(w);
        });
        worlds.clear();
        worlds.addAll(found);
        return true;
    }

    /**
     * Re-reads config.yml and re-resolves the hooked worlds, so that world-groups can be edited while the
     * server runs (BentoBox rewrites the file on shutdown from memory, which would otherwise discard a
     * live edit). Triggered by <code>/bbox reload</code>.
     */
    @Override
    public void onReload() {
        if (store == null) {
            return; // not fully loaded yet
        }
        loadSettings();
        if (getSettings() != null && !resolveWorlds()) {
            logWarning("No worlds could be hooked after the reload; keeping the previous list.");
        }
    }

    @Override
    public void allLoaded() {
        if (!resolveWorlds()) {
            logWarning("Did not hook into any worlds - disabling addon!");
            this.setState(State.DISABLED);
            return;
        }
        // Create the store
        store = new Store(this);
        // Register the listeners
        registerListener(new PlayerListener(this));
        // Now that worlds are known, register the economy commands and placeholders. The economy
        // provider itself was registered earlier, in onEnable, so it beats shop plugins that cache
        // their Vault provider during their own startup.
        if (economy != null) {
            registerEconomyCommands();
        }
    }

    @Override
    public void onEnable() {
        // Verify that we're not running on a YAML database
        if (this.getPlugin().getSettings().getDatabaseType().equals(DatabaseType.YAML)) {
            this.setState(State.DISABLED);
            this.logError("This addon is incompatible with YAML database. Please use another type, like JSON.");
            return;
        }
        // Register the Vault economy provider as early as possible (here in onEnable, not in
        // allLoaded) so it is in place before economy-consuming plugins (e.g. QuickShop) resolve
        // and cache their provider. The store, worlds and delegate are resolved lazily by
        // InvEconomy, so they do not need to exist yet.
        if (getSettings() != null && getSettings().isMoney()) {
            if (Bukkit.getPluginManager().getPlugin("Vault") == null) {
                logError("options.money is enabled but the Vault plugin is not installed - per-world money disabled.");
            } else {
                registerEconomyProvider();
                // BentoBox captured its VaultHook before us, so it (and addons that use it, e.g. Bank)
                // still points at the previous economy. Re-read the now-highest provider.
                refreshBentoBoxVaultHook();
            }
        }
    }

    /**
     * Creates and registers InvSwitcher's per-world economy at the highest Vault priority so it
     * intercepts every economy call. Runs once. The provider is lazy - it resolves the store and
     * the delegate economy on first use - so this can run before those are ready.
     */
    private void registerEconomyProvider() {
        if (economy != null) {
            return;
        }
        economy = new InvEconomy(this);
        Bukkit.getServicesManager().register(Economy.class, economy, getPlugin(), ServicePriority.Highest);

        // Dump the current economy provider chain (debug only) so it is clear we win the registration.
        if (getSettings().isEconomyDebug()) {
            logEconomyRegistrations();
        }
        // Vault re-hooks Essentials at Highest as it enables, and equal priorities are won by whoever
        // registered first. Once every plugin is up (and again later, for late hooks) demote the rest.
        Bukkit.getScheduler().runTask(getPlugin(), this::claimPrimaryEconomy);
        Bukkit.getScheduler().runTaskLater(getPlugin(), this::claimPrimaryEconomy, 200L);
    }

    /**
     * Makes InvSwitcher the primary Vault economy: every other provider registered above Low is
     * re-registered at Low, so it stays available as a delegate but no longer answers Vault lookups.
     */
    void claimPrimaryEconomy() {
        if (economy == null) {
            return;
        }
        var sm = Bukkit.getServicesManager();
        boolean changed = false;
        for (var reg : new java.util.ArrayList<>(sm.getRegistrations(Economy.class))) {
            Economy other = reg.getProvider();
            if (other == economy || reg.getPriority().ordinal() <= ServicePriority.Low.ordinal()) {
                continue;
            }
            sm.unregister(Economy.class, other);
            sm.register(Economy.class, other, reg.getPlugin(), ServicePriority.Low);
            changed = true;
            log("Economy provider '" + other.getName() + "' demoted to Low; InvSwitcher is the primary economy.");
        }
        if (changed) {
            refreshBentoBoxVaultHook();
        }
    }

    /**
     * Registers the economy commands and placeholders against the game modes whose worlds
     * InvSwitcher manages. Called from allLoaded, once worlds are known.
     */
    private void registerEconomyCommands() {
        PhManager phManager = new PhManager(this);
        getPlugin().getAddonsManager().getGameModeAddons().stream()
                .filter(gm -> worlds.contains(gm.getOverWorld()))
                .forEach(gm -> {
                    gm.getPlayerCommand().ifPresent(pc -> {
                        new BalanceCommand(this, pc);
                        new PayCommand(this, pc);
                    });
                    gm.getAdminCommand().ifPresent(ac -> new AdminMoneyCommand(this, ac));
                    if (!phManager.registerPlaceholders(gm)) {
                        logWarning("Could not register economy placeholders - no PlaceholderManager available.");
                    }
                    log("Per-world economy hooking into " + gm.getDescription().getName());
                });
    }


    @Override
    public void onDisable() {
        // Unregister our economy so a reload does not stack providers
        if (economy != null) {
            Bukkit.getServicesManager().unregister(Economy.class, economy);
            economy = null;
            // Re-point BentoBox's VaultHook at whatever economy remains (e.g. EssentialsC)
            refreshBentoBoxVaultHook();
        }
        // save cache
        if (store != null) {
            getStore().saveOnShutdown();
        }

    }

    /**
     * Re-runs BentoBox's VaultHook so it re-reads the highest-priority economy currently
     * registered with the services manager. BentoBox addons such as Bank hold this same hook
     * instance, so they pick up the change without needing to re-hook themselves.
     * <p>
     * If BentoBox has no stored VaultHook, its early Vault hook failed because no economy was
     * registered when BentoBox's early hooks ran (the standalone case: we are the only economy).
     * A failed hook is discarded by {@code HooksManager}, so {@link world.bentobox.bentobox.BentoBox#getVault()}
     * stays empty and there is nothing to refresh. Now that our provider is live, register a fresh
     * VaultHook so {@code getVault()} is populated for Bank and the rest of BentoBox.
     */
    private void refreshBentoBoxVaultHook() {
        Optional<VaultHook> vault = getPlugin().getVault();
        if (vault.isPresent()) {
            vault.get().hook();
        } else {
            getPlugin().getHooks().registerHook(new VaultHook());
        }
    }

    /**
     * Logs all registered Vault economy providers (highest priority first) and which one Vault
     * will hand out. Useful for confirming InvSwitcher won the registration and for spotting
     * consumers that cached a different provider before we registered.
     */
    private void logEconomyRegistrations() {
        log("Vault economy providers now registered (used by new lookups):");
        for (RegisteredServiceProvider<Economy> r : Bukkit.getServicesManager().getRegistrations(Economy.class)) {
            log(" - " + r.getProvider().getName() + " (" + r.getProvider().getClass().getName()
                    + ") priority=" + r.getPriority() + " registeredBy=" + r.getPlugin().getName());
        }
        RegisteredServiceProvider<Economy> top = Bukkit.getServicesManager().getRegistration(Economy.class);
        if (top != null) {
            log("Vault.getRegistration(Economy) returns: " + top.getProvider().getName() + " ("
                    + top.getProvider().getClass().getName() + ")");
        }
        log("If a shop/economy plugin still uses the old balance, it cached its provider before now "
                + "and must be loaded after BentoBox (or re-resolve on ServiceRegisterEvent).");
    }

    /**
     * @return the per-world economy, or null if money is disabled or Vault is absent
     */
    public InvEconomy getEconomy() {
        return economy;
    }


    /**
     * @return the store
     */
    public Store getStore() {
        return store;
    }

    /**
     * This method loads addon configuration settings in memory.
     */
    private void loadSettings() {
        this.settings = config.loadConfigObject();

        if (this.settings == null) {
            // Disable
            this.logError("InvSwitcher settings could not load! Addon disabled.");
            this.setState(State.DISABLED);
            return;
        }
        worldGroups.clear();
        for (String rule : this.settings.getWorldGroups()) {
            int eq = rule.lastIndexOf('=');
            if (eq > 0) {
                worldGroups.put(Pattern.compile(rule.substring(0, eq), Pattern.CASE_INSENSITIVE), rule.substring(eq + 1));
            }
        }
        // Save new version
        this.config.saveConfigObject(settings);
    }

    public Settings getSettings() {
        return this.settings;
    }

    /**
     * Get the hooked worlds
     * @return the worlds
     */
    public Set<World> getWorlds() {
        return worlds;
    }


}
