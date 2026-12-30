# Sonatype Nx2 publisher

This module provides an abstract publisher for use with Sonatype Nexus 2 provided services.

## Staging

In `implicit` mode (default, except for `apache-rao`) releases are deployed just like `maven-deploy-plugin` would do it, and Nexus selects the
staging repository. The staging repository has to be closed manually.

In `explicit` mode publisher opens a new staging repository with description, uploads the store into it, closes it and
waits for staging rules to be evaluated. If upload, close or any staging rule fails, the build fails. Njord never
releases or drops the staging repository, not even on failure: that is a manual step. Snapshots are never staged.

The URL of the staging repository is logged, and if there is current project, also written
to `target/<publisher>/staging-url.txt`.

The staging profile is evaluated by Nexus for the project the store was created from. If store has no such project, the
stored artifact with the shortest groupId and artifactId is used instead.

Explicit mode requires the Nexus Staging Plugin on server side.

Each key below is prefixed with `njord.publisher.<publisher>.`, or with `njord.` as shorthand:

| Configuration key      | Default value                        | Description                                                                         |
|------------------------|--------------------------------------|-------------------------------------------------------------------------------------|
| `stagingMode`          | `implicit` (`apache-rao`: `explicit`) | `implicit` or `explicit`                                                            |
| `stagingUrl`           | derived from release server URL      | Base URL of Nexus; needed only if release server URL does not have `/service/local/` |
| `stagingProfileId`     | evaluated by Nexus                   | Staging profile ID; needed if none or multiple profiles match                       |
| `stagingDescription`   | `VOTE <project.name> <version>`      | Description of the staging repository                                               |
| `stagingClose`         | `true`                               | If `false`, the staging repository is left open after upload                        |
| `waitForStatesTimeout` | `PT15M`                              | How long to wait for close                                                          |
| `waitForStatesSleep`   | `PT10S`                              | How long to sleep between checks                                                    |
