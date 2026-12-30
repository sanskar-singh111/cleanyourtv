"""Night light must not change a remote button on any TV: its service asks Android for no keys, no events and no window
content, and the Home button helper, which does take keys, knows nothing about it."""
import re
import unittest
from pathlib import Path

MAIN = Path(__file__).resolve().parents[1] / "launcher" / "app" / "src" / "main"
JAVA = MAIN / "java" / "com" / "gathin" / "tvhome"


class NightLightKeysTest(unittest.TestCase):
    def test_its_service_asks_for_no_keys(self):
        xml = re.sub(r"<!--.*?-->", "", (MAIN / "res/xml/night_light_service.xml").read_text(), flags=re.S)
        self.assertEqual(
            sorted(re.findall(r"android:(\w+)=", xml)), ["accessibilityFeedbackType", "description"])
        java = (JAVA / "NightLightService.java").read_text()
        for word in ("onKeyEvent", "setServiceInfo", "RemoteKeys"):
            self.assertNotIn(word, java)

    def test_it_is_declared_apart_from_the_home_button_helper(self):
        manifest = (MAIN / "AndroidManifest.xml").read_text()
        block = manifest.split('android:name=".NightLightService"')[1].split("</service>")[0]
        self.assertIn("@xml/night_light_service", block)
        self.assertNotIn("NightLight", (JAVA / "HomeKeyService.java").read_text())


if __name__ == "__main__":
    unittest.main()
