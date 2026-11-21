import unittest,json,pathlib,copy
from validate_pins import validate
class Pins(unittest.TestCase):
 def setUp(self):self.p=json.loads((pathlib.Path(__file__).parent/'pins.json').read_text())
 def test_actual(self):validate(self.p)
 def test_truncated_sdk(self):
  self.p['go_sdk_sha256']=self.p['go_sdk_sha256'][:-2]
  with self.assertRaises(AssertionError):validate(self.p)
 def test_compiler(self):
  self.p['go_version']='1.27.3'
  with self.assertRaises(AssertionError):validate(self.p)
 def test_source_revision(self):
  self.p['source_commit']='main'
  with self.assertRaises(AssertionError):validate(self.p)
if __name__=='__main__':unittest.main()
