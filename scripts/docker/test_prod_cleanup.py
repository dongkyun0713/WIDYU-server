"""LLD-0234: 배포 뒤 정리가 지금 것과 직전 성공 배포, 쓰는 중인 폴더를 지우지 않는지 확인한다."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
A, B, C, D = (character * 40 for character in "abcd")


class ProductionCleanupTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.releases = self.root / "releases"
        self.log = self.root / "commands.log"
        self.log.touch()
        self.bin = self.root / "bin"
        self.bin.mkdir()

    def release(self, name, age_minutes=120):
        path = self.releases / name
        script = path / "scripts/docker/prod-cleanup.sh"
        script.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / "scripts/docker/prod-cleanup.sh", script)
        os.utime(path, (time.time() - age_minutes * 60,) * 2)
        return path

    def cleanup(self, name, images=(), mounts=(), fail_on="never-matches"):
        docker = self.bin / "docker"
        docker.write_text(
            f"#!/usr/bin/env bash\nprintf '%s\\n' \"$*\" >> '{self.log}'\n"
            f"case \"$*\" in '{fail_on}'*) exit 1;; ps*) echo container;;\n"
            + "inspect*) " + "".join(f"echo '{mount}'\n" for mount in mounts) + ";;\n"
            + "images*) " + "".join(f"echo '{image}'\n" for image in images) + ";; esac\n")
        docker.chmod(0o755)
        return subprocess.run(
            ["bash", str(self.releases / name / "scripts/docker/prod-cleanup.sh")], capture_output=True, text=True,
            env={"PATH": f"{self.bin}:{os.environ['PATH']}", "DOCKER_IMAGE_NAME": "example/api", "IMAGE_TAG": name[:40]})

    def remaining(self):
        return sorted(path.name for path in self.releases.iterdir() if path.is_dir())

    def commands(self):
        return self.log.read_text()

    def test_keeps_current_and_previous_success_and_skips_failed_deploys(self):
        # a 성공, b 성공, c 실패(정리까지 오지 않음), d 성공
        for name in (f"{A}-1-1", f"{B}-2-1"):
            self.release(name)
            self.assertEqual(self.cleanup(name).returncode, 0)
        self.release(f"{C}-3-1")
        self.release(f"{D}-4-1")
        result = self.cleanup(f"{D}-4-1", images=(A, B, C, D, "latest"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.remaining(), [f"{B}-2-1", f"{D}-4-1"])
        removed = [line for line in self.commands().splitlines() if line.startswith("rmi")]
        self.assertEqual(removed, [f"rmi example/api:{A}", f"rmi example/api:{C}"])
        self.assertNotIn("volume", self.commands())
        self.assertNotIn("prune", self.commands())

    def test_judge_images_survive_even_in_the_same_repository(self):
        # 판정 서버 이미지는 docker load로 올려 둔 것이라 지우면 서버가 다시 받지 못한다.
        for name in (f"{A}-1-1", f"{B}-2-1"):
            self.release(name)
            self.cleanup(name)
        self.release(f"{C}-3-1")
        result = self.cleanup(f"{C}-3-1", images=(A, B, C, "ver2-f174a43", "ver3-f174a43", "<none>"))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([line for line in self.commands().splitlines() if line.startswith("rmi")], [f"rmi example/api:{A}"])
        listed = [line for line in self.commands().splitlines() if line.startswith("images")]
        self.assertTrue(all(line.startswith("images example/api ") for line in listed), listed)

    def test_first_deploy_and_redeploy_of_same_commit_do_not_lose_previous(self):
        self.release(f"{A}-1-1")
        self.release(f"{B}-2-1")
        result = self.cleanup(f"{A}-1-1", images=(A, B))
        self.assertIn("nothing removed", result.stdout)
        self.assertEqual(self.remaining(), [f"{A}-1-1", f"{B}-2-1"])
        self.cleanup(f"{B}-2-1", images=(A, B))
        self.release(f"{B}-3-1")
        result = self.cleanup(f"{B}-3-1", images=(A, B))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.remaining(), [f"{A}-1-1", f"{B}-3-1"])
        self.assertNotIn("rmi", self.commands())

    def test_keeps_mounted_fresh_and_unknown_directories(self):
        for name in (f"{A}-1-1", f"{B}-2-1"):
            self.release(name)
            self.cleanup(name)
        self.release(f"{D}-4-1")
        self.release(f"{C}-9-1", age_minutes=0)
        (self.releases / "manual-backup").mkdir()
        self.cleanup(f"{D}-4-1", mounts=(f"{self.releases}/{A}-1-1/monitoring/loki/loki-config.prod.yml",))
        self.assertEqual(self.remaining(), sorted([f"{A}-1-1", f"{B}-2-1", f"{C}-9-1", f"{D}-4-1", "manual-backup"]))

    def test_removes_nothing_when_running_containers_are_unknown(self):
        for name in (f"{A}-1-1", f"{B}-2-1"):
            self.release(name)
            self.cleanup(name)
        self.release(f"{C}-3-1")
        self.assertNotEqual(self.cleanup(f"{C}-3-1", images=(A, B, C), fail_on="ps").returncode, 0)
        self.assertEqual(len(self.remaining()), 3)
        self.assertNotIn("rmi", self.commands())

    def test_does_nothing_outside_a_release_directory(self):
        self.release("checkout")
        self.release(f"{A}-1-1")
        result = self.cleanup("checkout", images=(A,))
        self.assertEqual(result.returncode, 0)
        self.assertEqual(self.commands(), "")
        self.assertEqual(self.remaining(), [f"{A}-1-1", "checkout"])


if __name__ == "__main__":
    unittest.main()
