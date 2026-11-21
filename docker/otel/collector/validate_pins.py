import pathlib,json,re
R=pathlib.Path(__file__).resolve().parent
def validate(p):
 assert p['go_version']=='1.27.4'
 for k,v in p.items():
  if k.endswith('sha256'):assert re.fullmatch('[0-9a-f]{64}',v),(k,'hash')
 assert re.fullmatch('[0-9a-f]{40}',p['source_commit'])
 assert re.fullmatch('[0-9a-f]{64}',p['binary_sha256'])
 return p
if __name__=='__main__':validate(json.loads((R/'pins.json').read_text()))
