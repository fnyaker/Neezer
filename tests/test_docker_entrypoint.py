# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""docker/entrypoint.sh, run for real against a fake `neezer-cli`.

Upgrading a server just works (rule 7): a deployment whose compose file still
carries the documented placeholder password must keep booting when its admin
account already exists; only a brand-new database refuses it.
"""

import configparser
import os
import shutil
import stat
import subprocess
import tempfile
import unittest

ENTRYPOINT = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "docker",
    "entrypoint.sh",
)

FAKE_CLI = r"""#!/bin/sh
# usage in tests: FAKE_USERS="admin bob" lists those users.
echo "cli $*" >> "$FAKE_LOG"
case "$1 $2" in
    "db uri") echo "sqlite:////data/db/neezer.db" ;;
    "user list")
        echo "Name		Admin	Jukebox	Email"
        echo "----		-----	-------	-----"
        for u in $FAKE_USERS; do printf '%-16s*\t\t\n' "$u"; done
        [ -z "$FAKE_LIST_FAILS" ] || exit 1
        ;;
    "user add")
        cat > /dev/null
        echo "added" >> "$FAKE_LOG"
        ;;
esac
exit 0
"""


@unittest.skipUnless(shutil.which("sh"), "needs a POSIX shell")
class EntrypointAdminTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.log = os.path.join(self.tmp, "log")
        open(self.log, "w").close()
        cli = os.path.join(self.tmp, "neezer-cli")
        with open(cli, "w") as f:
            f.write(FAKE_CLI)
        os.chmod(cli, os.stat(cli).st_mode | stat.S_IXUSR)
        gun = os.path.join(self.tmp, "gunicorn")
        with open(gun, "w") as f:
            f.write("#!/bin/sh\necho SERVER-STARTED\n")
        os.chmod(gun, os.stat(gun).st_mode | stat.S_IXUSR)

    def run_entrypoint(self, password, users="", list_fails=False, **more):
        env = {
            "PATH": self.tmp + os.pathsep + os.environ["PATH"],
            "FAKE_LOG": self.log,
            "FAKE_USERS": users,
            "NEEZER_ADMIN_USER": "admin",
            "NEEZER_ADMIN_PASSWORD": password,
            "NEEZER_CONFIG": os.path.join(self.tmp, "neezer.conf"),
            **more,
        }
        if list_fails:
            env["FAKE_LIST_FAILS"] = "1"
        proc = subprocess.run(
            ["sh", ENTRYPOINT, "gunicorn"],
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        with open(self.log) as f:
            return proc, f.read()

    def test_existing_admin_with_placeholder_password_still_boots(self):
        proc, log = self.run_entrypoint("changeme", users="admin bob")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("SERVER-STARTED", proc.stdout)
        self.assertNotIn("added", log)  # no creation attempted
        self.assertIn("placeholder", proc.stderr)  # but the operator is told

    def test_new_database_refuses_the_placeholder_password(self):
        proc, log = self.run_entrypoint("changeme", users="bob")
        self.assertEqual(proc.returncode, 1)
        self.assertNotIn("SERVER-STARTED", proc.stdout)
        self.assertNotIn("added", log)

    def test_real_password_creates_the_admin(self):
        proc, log = self.run_entrypoint("a-real-secret-9", users="")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("added", log)

    def test_unreadable_user_list_does_not_loop_the_container(self):
        # The database cannot answer: refusing would be a restart loop for a
        # reason the placeholder has nothing to do with.
        proc, _ = self.run_entrypoint("changeme", users="", list_fails=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("SERVER-STARTED", proc.stdout)

    def rendered(self, **env):
        """The configuration the server reads, and the default folder it is told."""
        gun = os.path.join(self.tmp, "gunicorn")
        with open(gun, "w") as f:
            f.write('#!/bin/sh\necho "default=$NEEZER_DEFAULT_ARCHIVE_DIR"\n')
        proc, _ = self.run_entrypoint("a-real-secret-9", users="admin", **env)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("default=/data/archive", proc.stdout)
        conf = configparser.RawConfigParser()
        conf.read(os.path.join(self.tmp, "neezer.conf"))
        return {name: dict(conf[name]) for name in conf.sections()}

    def test_the_archive_folder_does_not_need_an_arl(self):
        """DEEZER_ARCHIVE_DIR was read only inside the ARL's branch: without one
        the server had no archive at all."""
        conf = self.rendered(DEEZER_ARCHIVE_DIR="/music", DEEZER_SCAN_LOCAL="no", DEEZER_SYNC_USER="admin")
        self.assertEqual(conf["deezer"], {"archive_dir": "/music", "scan_local": "no"})
        conf = self.rendered(NEEZER_ARCHIVE_DIR="/music")
        self.assertEqual(conf, {"base": {"archive_dir": "/music"}})

    def test_the_environment_of_a_server_with_an_arl_renders_as_before(self):
        conf = self.rendered(DEEZER_ARL="x" * 192, DEEZER_SYNC_USER="admin")
        self.assertEqual(conf["deezer"]["archive_dir"], "/data/archive")
        self.assertEqual(conf["deezer"]["sync_user"], "admin")
        self.assertNotIn("base", conf)


if __name__ == "__main__":
    unittest.main()
