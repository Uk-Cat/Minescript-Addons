package com.minescript.addons.command;

import com.minescript.addons.client.MinescriptErrorHandler;
import com.minescript.addons.MinescriptAddonsMod;
import com.minescript.addons.config.ModConfig;
import com.minescript.addons.data.RepoEntry;
import com.minescript.addons.download.GitHubAPI;
import com.minescript.addons.manager.FileHasher;
import com.minescript.addons.manager.ScriptManager;
import com.minescript.addons.manager.UpdateManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class ModCommands {
    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("minescriptcopy")
                .executes(context -> {
                    String error = MinescriptErrorHandler.lastError;
                    if (error != null) {
                        Minecraft.getInstance().keyboardHandler.setClipboard(error);
                        context.getSource().sendFeedback(
                            Component.literal("Copied to clipboard").withStyle(ChatFormatting.GREEN)
                        );
                    } else {
                        context.getSource().sendFeedback(
                            Component.literal("No error to copy").withStyle(ChatFormatting.RED)
                        );
                    }
                    return 1;
                })
            );

            dispatcher.register(ClientCommandManager.literal("install")
                .then(ClientCommandManager.argument("name", com.mojang.brigadier.arguments.StringArgumentType.greedyString())
                    .executes(context -> {
                        String name = com.mojang.brigadier.arguments.StringArgumentType.getString(context, "name");
                        executeInstall(context.getSource(), name);
                        return 1;
                    })
                )
            );

            dispatcher.register(ClientCommandManager.literal("setpath")
                .then(ClientCommandManager.argument("path", com.mojang.brigadier.arguments.StringArgumentType.greedyString())
                    .executes(context -> {
                        String path = com.mojang.brigadier.arguments.StringArgumentType.getString(context, "path");
                        executeSetPath(context.getSource(), path);
                        return 1;
                    })
                )
            );

            dispatcher.register(ClientCommandManager.literal("update")
                .then(ClientCommandManager.argument("name", com.mojang.brigadier.arguments.StringArgumentType.greedyString())
                    .executes(context -> {
                        String name = com.mojang.brigadier.arguments.StringArgumentType.getString(context, "name");
                        executeUpdate(context.getSource(), name);
                        return 1;
                    })
                )
                .executes(context -> {
                    executeUpdate(context.getSource(), "all");
                    return 1;
                })
            );

            dispatcher.register(ClientCommandManager.literal("install_mappings")
                .executes(context -> {
                    executeInstallMappings(context.getSource());
                    return 1;
                })
            );
        });
    }

    private static void executeInstallMappings(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source) {
        source.sendFeedback(
            Component.literal("Mappings install: run /install_mappings from Minescript's command handler to download client mappings.")
                .withStyle(ChatFormatting.YELLOW)
        );
    }

    private static void executeSetPath(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String path) {
        ModConfig config = MinescriptAddonsMod.getConfig();
        config.setScriptFolder(path);
        source.sendFeedback(Component.literal("Script folder set to: " + path));
    }

    private static void executeInstall(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String input) {
        ModConfig config = MinescriptAddonsMod.getConfig();

        List<RepoEntry> allRepos = new ArrayList<>(ModConfig.loadCuratedRepos());

        RepoEntry found = null;
        for (RepoEntry repo : allRepos) {
            if (repo.getName().equalsIgnoreCase(input) || repo.getUrl().equalsIgnoreCase(input)) {
                found = repo;
                break;
            }
        }
        if (found == null) {
            for (RepoEntry repo : allRepos) {
                if (repo.getName().toLowerCase().contains(input.toLowerCase())
                    || repo.getUrl().toLowerCase().contains(input.toLowerCase())) {
                    found = repo;
                    break;
                }
            }
        }

        if (found != null) {
            installRepo(source, config, found);
            return;
        }

        if (!input.contains("github.com")) {
            source.sendError(Component.literal("Repo not found: " + input));
            return;
        }

        if (input.contains("/blob/")) {
            downloadBlob(source, config, input);
        } else {
            RepoEntry temp = RepoEntry.fromUrl(input, null);
            if (temp.getOwner() == null) {
                source.sendError(Component.literal("Invalid GitHub URL: " + input));
                return;
            }
            installRepo(source, config, temp);
        }
    }

    private static void downloadBlob(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, ModConfig config, String url) {
        String rawUrl = url.replace("github.com", "raw.githubusercontent.com")
            .replace("/blob/", "/");
        String fileName = url.substring(url.lastIndexOf('/') + 1);

        source.sendFeedback(Component.literal("Downloading: " + fileName));
        Path folder = ScriptManager.getScriptFolder(config.getScriptFolder());

        GitHubAPI.downloadFile(fileName, rawUrl, folder).thenAccept(result -> {
            if (result.success()) {
                // Single-file blob links have no contents-API sha; seed hashmap with local hash only.
                String localHash = FileHasher.sha256(folder.resolve(result.fileName()));
                config.recordInstall(result.fileName(), "", localHash, url, rawUrl);
                source.sendFeedback(Component.literal("Downloaded: " + result.fileName()));
            } else {
                source.sendError(Component.literal("Failed: " + result.errorMessage()));
            }
        });
    }

    private static void installRepo(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, ModConfig config, RepoEntry target) {
        source.sendFeedback(Component.literal("Installing: " + target.getName()));

        GitHubAPI.listScriptFiles(target).thenAccept(files -> {
            if (files.isEmpty()) {
                source.sendError(Component.literal("No script files found in " + target.getName()));
                return;
            }
            source.sendFeedback(Component.literal("Found " + files.size() + " files"));
            Path folder = ScriptManager.getScriptFolder(config.getScriptFolder());

            List<CompletableFuture<GitHubAPI.DownloadResult>> futures = new ArrayList<>();
            // Pair each future with its remote entry so we can seed the hashmap (file -> sha).
            List<RepoEntry.ScriptFile> remotes = new ArrayList<>();
            for (RepoEntry.ScriptFile file : files) {
                Path existing = folder.resolve(file.getName());
                boolean alreadyThere = java.nio.file.Files.exists(existing)
                    || config.getInstalledScripts().containsKey(file.getName());
                CompletableFuture<GitHubAPI.DownloadResult> f = alreadyThere
                    ? UpdateManager.updateFile(target, file, config, folder)
                    : UpdateManager.installFile(target, file, config, folder);
                futures.add(f);
                remotes.add(file);
            }

            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).thenRun(() -> {
                int success = 0;
                int fail = 0;
                StringBuilder details = new StringBuilder();
                for (CompletableFuture<GitHubAPI.DownloadResult> f : futures) {
                    GitHubAPI.DownloadResult result = f.join();
                    if (result.success()) {
                        success++;
                    } else {
                        fail++;
                        details.append("\n  ").append(result.fileName()).append(": ").append(result.errorMessage());
                    }
                }
                String msg = "Installed " + success + "/" + (success + fail) + " files";
                if (fail > 0) {
                    source.sendError(Component.literal(msg + details.toString()));
                } else {
                    source.sendFeedback(Component.literal(msg));
                }
            });
        }).exceptionally(e -> {
            source.sendError(Component.literal("Failed: " + e.getMessage()));
            return null;
        });
    }

    private static void executeUpdate(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String input) {
        ModConfig config = MinescriptAddonsMod.getConfig();
        Path folder = ScriptManager.getScriptFolder(config.getScriptFolder());

        List<RepoEntry> allRepos = new ArrayList<>(ModConfig.loadCuratedRepos());

        List<RepoEntry> targets = new ArrayList<>();
        if (input.equalsIgnoreCase("all")) {
            // Only re-check repos we have actually installed something from (hashmap sources + legacy names).
            java.util.Set<String> knownUrls = new java.util.HashSet<>();
            for (ModConfig.InstalledScript s : config.getInstalledScripts().values()) {
                if (!s.getRepoUrl().isEmpty()) knownUrls.add(s.getRepoUrl());
            }
            for (RepoEntry repo : allRepos) {
                if (knownUrls.contains(repo.getUrl())) targets.add(repo);
            }
            if (targets.isEmpty()) {
                // Fallback: nothing tracked yet, check everything so legacy installs get a baseline.
                targets.addAll(allRepos);
            }
        } else {
            for (RepoEntry repo : allRepos) {
                if (repo.getName().equalsIgnoreCase(input) || repo.getUrl().equalsIgnoreCase(input)
                    || repo.getName().toLowerCase().contains(input.toLowerCase())) {
                    targets.add(repo);
                    break;
                }
            }
            if (targets.isEmpty() && input.contains("github.com")) {
                targets.add(RepoEntry.fromUrl(input, null));
            }
        }

        if (targets.isEmpty()) {
            source.sendError(Component.literal("No matching repo for update check: " + input));
            return;
        }

        source.sendFeedback(Component.literal("Checking for updates (" + targets.size() + " repos)..."));
        List<CompletableFuture<Void>> checks = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger updated = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger upToDate = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger failed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger locallyModifiedSkipped = new java.util.concurrent.atomic.AtomicInteger();

        for (RepoEntry repo : targets) {
            checks.add(UpdateManager.checkRepoForUpdates(repo, config, folder).thenCompose(infos -> {
                List<CompletableFuture<GitHubAPI.DownloadResult>> ups = new ArrayList<>();
                for (UpdateManager.UpdateInfo info : infos) {
                    if (info.installed() && info.updateAvailable() && info.locallyModified()) {
                        // Never clobber local edits silently; the GUI offers an explicit overwrite confirm.
                        locallyModifiedSkipped.incrementAndGet();
                        source.sendError(Component.literal("Skipped (locally modified, update manually via GUI): " + info.remoteFile().getName()));
                    } else if (info.installed() && info.updateAvailable()) {
                        ups.add(UpdateManager.updateFile(repo, info.remoteFile(), config, folder));
                    } else if (info.installed()) {
                        upToDate.incrementAndGet();
                    }
                }
                if (ups.isEmpty()) return CompletableFuture.completedFuture(null);
                return CompletableFuture.allOf(ups.toArray(new CompletableFuture[0])).thenRun(() -> {
                    for (CompletableFuture<GitHubAPI.DownloadResult> u : ups) {
                        try {
                            if (u.join().success()) updated.incrementAndGet();
                            else failed.incrementAndGet();
                        } catch (Exception e) {
                            failed.incrementAndGet();
                        }
                    }
                });
            }).exceptionally(e -> {
                failed.incrementAndGet();
                return null;
            }));
        }

        CompletableFuture.allOf(checks.toArray(new CompletableFuture[0])).thenRun(() -> {
            source.sendFeedback(Component.literal(
                "Update check done: " + updated.get() + " updated, "
                    + upToDate.get() + " up to date, " + failed.get() + " failed"
                    + (locallyModifiedSkipped.get() > 0 ? ", " + locallyModifiedSkipped.get() + " skipped (locally modified)" : "")));
        });
    }
}
