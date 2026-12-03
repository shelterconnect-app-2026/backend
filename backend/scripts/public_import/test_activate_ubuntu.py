import importlib.util
from pathlib import Path
import unittest
spec=importlib.util.spec_from_file_location('activation',Path(__file__).with_name('activate_ubuntu.py'))
activation=importlib.util.module_from_spec(spec);spec.loader.exec_module(activation)

class ActivationTest(unittest.TestCase):
    def test_flags_preserve_unrelated_keys_and_do_not_duplicate_settings(self):
        original=b'# existing\nPIXELLAB_API_KEY=private-existing\nASSET_WORKER_ENABLED=false\nPUBLIC_ANIMAL_IMPORT_ENABLED=false\nOTHER=value\n'
        result=activation.merge_flags(original,activation.FLAGS)
        self.assertIn(b'PIXELLAB_API_KEY=private-existing\n',result)
        self.assertIn(b'OTHER=value\n',result)
        self.assertEqual(result.count(b'PUBLIC_ANIMAL_IMPORT_ENABLED='),1)
        self.assertEqual(result.count(b'ASSET_WORKER_ENABLED='),1)
        self.assertEqual(activation.merge_flags(result,activation.FLAGS),result)
    def test_sql_literal_quotes_the_operator_note(self):
        self.assertEqual(activation.literal("operator's choice"),"'operator''s choice'")
    def test_reviewed_launcher_is_nonblocking_and_never_accepts_credentials_on_the_command_line(self):
        text=Path(activation.__file__).read_text()
        self.assertIn("'--no-block'",text)
        self.assertNotIn('getpass',text)
        self.assertNotIn('api-key',text)

if __name__=='__main__':unittest.main()
