import importlib.util
from pathlib import Path
import unittest
spec=importlib.util.spec_from_file_location('activation',Path(__file__).with_name('activate_ubuntu.py'))
activation=importlib.util.module_from_spec(spec);spec.loader.exec_module(activation)

class ActivationTest(unittest.TestCase):
    def test_three_calendar_months_match_the_server_at_year_and_leap_day_boundaries(self):
        from datetime import date
        for end,start in [('2026-12-04','2026-09-04'),('2026-01-01','2025-10-01'),('2026-05-31','2026-02-28'),('2024-05-31','2024-02-29')]:
            self.assertEqual(activation.discovery_start(date.fromisoformat(end)),date.fromisoformat(start))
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
    def test_multiline_aggregate_and_transaction_tags_are_parsed_as_one_value(self):
        raw='BEGIN\n{"enabled":true,"recent":[{"stage":"PUBLISHED"},\n {"stage":"QUEUED"}]}\nROLLBACK\n'
        result=activation.parse_sql_json(raw)
        self.assertEqual([r['stage'] for r in result['recent']],['PUBLISHED','QUEUED'])
        for invalid in ['{}\n{}','BEGIN\nnot-json\nROLLBACK','[]']:
            with self.assertRaises((ValueError,RuntimeError)):activation.parse_sql_json(invalid)
    def test_observer_failure_preserves_activation_and_last_known_progress(self):
        import json,tempfile
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'status.json').write_text(json.dumps({'phase':'enabled','progress':{'enabled':True}}))
            with patch.object(activation,'ROOT',root),patch.object(activation,'publish',side_effect=lambda row:row):
                result=activation.record_observation_failure(ValueError())
            self.assertEqual(result['phase'],'enabled')
            self.assertEqual(result['verification'],'observation_failed')
            self.assertEqual(result['progress'],{'enabled':True})
    def test_reviewed_launcher_is_nonblocking_and_never_accepts_credentials_on_the_command_line(self):
        text=Path(activation.__file__).read_text()
        self.assertIn("'--no-block'",text)
        self.assertNotIn('getpass',text)
        self.assertNotIn('api-key',text)

if __name__=='__main__':unittest.main()
