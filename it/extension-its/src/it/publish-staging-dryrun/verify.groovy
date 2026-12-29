/*
 * Copyright (c) 2023-2024 Maveniverse Org.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v20.html
 */
File log1f = new File( basedir, 'log-1.log' )
assert log1f.exists()
var log1 = log1f.text

File log3f = new File( basedir, 'log-3.log' )
assert log3f.exists()
var log3 = log3f.text

File log4f = new File( basedir, 'log-4.log' )
assert log4f.exists()
var log4 = log4f.text

// first run:
assert log1.contains("[INFO] Njord ${projectVersion} session created")

// third run: version is of the staged store, not of the current project
assert log3.contains("[INFO] Publishing publish-staging-dryrun-00001 ")
assert log3.contains("Dry run; explicit staging at https://repository.apache.org: profile '(evaluated by server)', description 'VOTE Staging Dry Run 1.0.0', close true")
assert log3.contains("Dry run; not publishing 'publish-staging-dryrun-00001' to 'apache-rao' service")

// fourth run:
assert !log4.contains("explicit staging")
assert log4.contains("Dry run; not publishing 'publish-staging-dryrun-00001' to 'apache-rao' service")
assert !new File( basedir, "target/apache-rao").exists()
