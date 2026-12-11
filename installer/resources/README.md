# Installer Resources (`resources/`)

Files that get bundled into the installed I2P package. These are the scripts, configurations, themes, and support files that end up in the user's I2P installation directory.

## Contents

| Directory              | Description                                              |
| ---------------------- | -------------------------------------------------------- |
| `platform-specific/`   | Platform-specific resources (see below)                  |
| `blocklist/`           | IP blocklist files and update scripts                    |
| `certificates/`        | SSL/TLS certificates                                     |
| `console/`             | Router console resources (themes, proxy, readme)         |
| `eepsite/`             | Jetty configuration for the local eepsite                |
| `eepsite-jetty9.3/`    | Jetty 9.3 variant of eepsite config                      |
| `geoip/`               | GeoIP database files                                     |
| `initialNews/`         | First-run news content                                   |
| `locale/`              | Compiled translation bundles                             |
| `package-lists/`       | Offline javadoc link inventories for external APIs       |

## Package Lists

`package-lists/` holds the `package-list` files javadoc uses to link our API
docs into other projects' documentation offline (`-linkoffline`). Each directory
is named by a `<link offline="true">` element in `build.xml`,
`core/java/build.xml` or `apps/jetty/build.xml`, and that link's href comes from
a `*.docs.url` entry in `build.properties`. To refresh a list, copy the one the
site publishes at `<href>package-list`.

There is no `jetty/` list: no host serves the Jetty 9.3.30 javadoc we compile
against, so those types stay unlinked rather than pointing at a page that
redirects to the Jetty 12 docs.
`tools/scripts/tests/checkpackagelists.sh` keeps the lists, the properties and
the build files in step.

## Platform-Specific Resources

Platform-specific resources are organized under `platform-specific/`:

| Directory                                 | Description                              |
| ----------------------------------------- | ---------------------------------------- |
| `platform-specific/windows/`              | Windows batch scripts, icons, service    |
| `platform-specific/macos/`                | macOS scripts (launchd, service install) |
| `platform-specific/unix/`                 | Unix/Linux scripts (i2prouter, systemd)  |
| `platform-specific/unix/man/`             | Unix manual pages                        |
| `platform-specific/unix/locale-man/`      | Manual page translations                 |
| `platform-specific/unix/bash-completion/` | Shell completion scripts                 |

## Console Resources

Console-specific resources are organized under `console/`:

| Directory                       | Description                                     |
| ------------------------------- | ----------------------------------------------- |
| `console/themes/`               | Router console and i2psnark UI themes           |
| `console/themes/console/`       | Console themes (classic, dark, light, midnight) |
| `console/themes/snark/`         | i2psnark themes                                 |
| `console/themes/susimail/`      | Susimail themes                                 |
| `console/proxy/`                | HTTP proxy error message templates              |
| `console/readme/`               | First-run readme content                        |

## Key Files

- `platform-specific/unix/i2prouter` - Main router startup script (template)
- `platform-specific/unix/i2prouter.service` - Systemd service unit (template)
- `platform-specific/unix/runplain.sh` - Plain Java launcher (no wrapper)
- `platform-specific/unix/graceful_update` - Graceful update script
- `clients.config` - Client configuration
- `router.testnet.config` - Test network configuration