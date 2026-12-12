This Mod is an addon to [Minescript](https://modrinth.com/mod/minescript). Minescript is a Minecraft mod that allows you to control/interact with the game using python/pyjinn script created by [Maxuser](https://modrinth.com/user/maxuser).

This Minescript Addons Mod allows you to install community made script with only the link.

You will need [ModMenu](https://modrinth.com/mod/modmenu) as a required dependency.

### Commands:
```
/install [Github Repo]
```
```
/SetPath [Path Directory]
```

### **Features:**
- Ability to download script from just github link View the repository and Author in your browser at the click of a button.
- Download scripts with only commands
- Shortcuts in pause screen
- Copy error messages for easier debugging
- Update scripts
- Automatically set python path in Config.txt
- Auto help with specific error (mappings only for now)
- Built-in Docs


### **Planned features:** 
- Downloading multiple repos from a json text for easy transfer between profiles
- Interface to run and kill script
- Dictionary to allow for cross compatibility with scripts between 1.21.x and 26.1+

The Mod is currently only made for 1.21.5 to 1.21.11 Fabric, other version may soon come however that is not guaranteed.

Maintainer note: the root `URLS.json` is the curated list fetched from GitHub at runtime, while `src/main/resources/URLS.json` is the bundled first-run seed — keep the two in sync.
