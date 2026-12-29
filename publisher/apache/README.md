# Apache publisher

This module implements one publisher for ASF https://repository.apache.org/ hosted Sonatype Nexus 2 instance.
If you are set up for Apache releases against this instance already (ie using ASF Maven Parent POM)
there is nothing needed to be done.

This publisher is **always available**.

* Publisher ID: `apache-rao`.
* Configuration source: `properties` (`njord.properties`, Maven System properties, Maven User Properties or Project properties)
* Configuration:

| Configuration                 | Configuration key                                 | Default value            |
|-------------------------------|---------------------------------------------------|--------------------------|
| Release server ID (for auth)  | `njord.publisher.apache-rao.releaseRepositoryId`  | `apache.releases.https`  |
| Snapshot server ID (for auth) | `njord.publisher.apache-rao.snapshotRepositoryId` | `apache.snapshots.https` |

If there is current project with distribution management, server IDs are taken from there.

Server URLs are fixed:
* Release: `https://repository.apache.org/service/local/staging/deploy/maven2/`
* Snapshot: `https://repository.apache.org/content/repositories/snapshots/`

## Staging

When publishing a release, Njord opens a staging repository, uploads the store into it, closes it and waits for
the staging rules:

```
mvn njord:publish -Dnjord.publisher=apache-rao
```

The staging repository gets description `VOTE <project.name> <version>`, and its URL (for the vote) is logged and
written to `target/apache-rao/staging-url.txt`. After the vote, release or drop the staging repository
on https://repository.apache.org/. If publishing fails, the staging repository has to be dropped there as well.

To have the staging repository selected by Nexus and to close it manually, use `-Dnjord.stagingMode=implicit`.

See [Sonatype Nx2 publisher](../sonatype-nx2/README.md#staging) for all the configuration keys.
