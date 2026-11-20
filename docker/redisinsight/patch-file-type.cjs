// Backport of MIT-licensed file-type commit 319abf871b50ba2fa221b4a7050059f1ae096f4f.
// Keep the vendor's CommonJS API and its package version; the security receipt identifies the backport.
const fs = require('fs'), crypto = require('crypto'), cp = require('child_process'), assert = require('assert');
const dir='/usr/src/app/redisinsight/api/node_modules/nestjs-form-data/node_modules/file-type';
const file=dir+'/core.js', before=fs.readFileSync(file,'utf8');
const sha=s=>crypto.createHash('sha256').update(s).digest('hex');
assert.equal(sha(before),'34e07cdaeb5c2df273758ba60d8630008571ac350b5fde134ced0bba7948a6d7');
const crafted='3026b2758e66cf11a6d9000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000';
function probe(hex){return cp.spawnSync(process.execPath,['-e',`require(${JSON.stringify(dir)}).fromBuffer(Buffer.from(process.argv[1],'hex')).then(x=>console.log(JSON.stringify(x))).catch(e=>{console.error(e);process.exit(1)})`,hex],{encoding:'utf8',timeout:2000,maxBuffer:65536});}
const red=probe(crafted);assert.equal(red.error?.code,'ETIMEDOUT','unpatched control must reproduce the bounded hang');
let after=before;
for(const [a,b] of [[
'\t\twhile (tokenizer.position + 24 < tokenizer.fileInfo.size) {\n\t\t\tconst header = await readHeader();',
'\t\twhile (tokenizer.position + 24 < tokenizer.fileInfo.size) {\n\t\t\tconst previousPosition = tokenizer.position;\n\t\t\tconst header = await readHeader();'],[
'\t\t\tawait tokenizer.ignore(payload);\n\t\t}\n\n\t\t// Default to ASF generic extension',
'\t\t\tawait tokenizer.ignore(payload);\n\n\t\t\t// Upstream ASF non-progress guard (CVE-2026-31808).\n\t\t\tif (tokenizer.position <= previousPosition) {\n\t\t\t\tbreak;\n\t\t\t}\n\t\t}\n\n\t\t// Default to ASF generic extension']]){assert.equal(after.split(a).length,2,'unique backport anchor');after=after.replace(a,b);}
fs.writeFileSync(file,after);
const results=[];
for(let pass=1;pass<=2;pass++){
 for(const [name,hex,ext] of [['malformed-asf',crafted,'asf'],['gif','47494638396101000100800000000000ffffff21f90401000000002c00000000010001000002024401003b','gif'],['jpeg','ffd8ffe000104a46494600010100000100010000','jpg']]){
  const r=probe(hex);assert.equal(r.status,0,JSON.stringify(r));assert.equal(JSON.parse(r.stdout).ext,ext);results.push({pass,name,result:'PASS'});
 }
}
fs.mkdirSync('/opt/pointsman-security',{recursive:true});
const receipt={advisory:'CVE-2026-31808',upstream:'319abf871b50ba2fa221b4a7050059f1ae096f4f',file,before:sha(before),after:sha(after),rawPackageVersion:'16.5.4',unpatchedControl:'ETIMEDOUT at 2000ms',tests:results,scope:'backported parser non-progress guard; raw scanner advisory must remain visible'};
fs.writeFileSync('/opt/pointsman-security/file-type-backport.json',JSON.stringify(receipt,null,2)+'\n');console.log(JSON.stringify(receipt));
