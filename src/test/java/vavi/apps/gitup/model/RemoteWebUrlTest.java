/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.model;

import org.junit.jupiter.api.Test;

import vavi.apps.gitup.model.GitRepo.Remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;


/**
 * RemoteWebUrlTest. the sidebar's "Open in the Browser" url conversion.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-11-25 nsano initial version <br>
 */
class RemoteWebUrlTest {

    static final String[] CONVERTS = {
        "https://github.com/umjammer/vavi-apps-gitup.git, https://github.com/umjammer/vavi-apps-gitup",
        "https://github.com/umjammer/vavi-apps-gitup, https://github.com/umjammer/vavi-apps-gitup",
        "https://github.com/umjammer/vavi-apps-gitup/, https://github.com/umjammer/vavi-apps-gitup",
        "https://user:token@github.com/u/r.git, https://github.com/u/r",
        "http://example.com:8080/u/r.git, http://example.com:8080/u/r",
        "git@github.com:umjammer/vavi-apps-gitup.git, https://github.com/umjammer/vavi-apps-gitup",
        "github.com:u/r, https://github.com/u/r",
        "ssh://git@github.com/u/r.git, https://github.com/u/r",
        "ssh://git@gitlab.example.com:2222/g/s/r.git, https://gitlab.example.com/g/s/r",
        "git://github.com/u/r.git, https://github.com/u/r",
    };

    @Test
    void converts() {
        for (String c : CONVERTS) {
            String[] p = c.split(", ");
            assertEquals(p[1], Remote.webUrl(p[0]), p[0]);
            assertEquals(p[1], new Remote("origin", p[0], null).webUrl(), p[0]);
        }
    }

    @Test
    void noWebPage() {
        for (String url : new String[] {"/Users/foo/repo.git", "../repo", "file:///Users/foo/repo.git", "C:\\repo", "./a:b", null}) {
            assertNull(Remote.webUrl(url), url);
        }
    }
}
