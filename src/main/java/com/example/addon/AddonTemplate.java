package com.example.addon;

import meteordevelopment.meteorclient.addons.GithubRepo;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.commands.Commands;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class AddonTemplate extends MeteorAddon {
    public static final Category CATEGORY = new Category("BlockLoop");
    public static final Category FISH_CATEGORY = new Category("Auto-Fish");

    @Override
    public void onInitialize() {
        BlockLoopModule module = new BlockLoopModule();
        Modules.get().add(module);
        Commands.add(new BlockLoopCommand(module));

        Modules.get().add(new AutoFishModule());
        Modules.get().add(new FishDebugModule());
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
        Modules.registerCategory(FISH_CATEGORY);
    }

    @Override
    public String getPackage() {
        return "com.example.addon";
    }

    @Override
    public GithubRepo getRepo() {
        return new GithubRepo("example", "blockloop");
    }
}
