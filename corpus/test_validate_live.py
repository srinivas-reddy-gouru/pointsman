import io
import json
import time
import unittest
from unittest.mock import patch
import validate_live as live
import build_live_plan as build


def chunk(delta=None, finish=None, usage=None):
    return {'id':'chatcmpl-test','object':'chat.completion.chunk','created':1,'model':'test',
            'choices':[{'index':0,'delta':delta or {},'finish_reason':finish}],
            **({'usage':usage} if usage else {})}


def wire(*events, done=True):
    text=''.join('data: '+json.dumps(e)+'\n\n' for e in events)
    return io.BytesIO((text+('data: [DONE]\n\n' if done else '')).encode())


class StreamContractTest(unittest.TestCase):
    def test_truncated_stream_is_not_success(self):
        with self.assertRaisesRegex(ValueError,'without'):
            live.assemble_sse(wire(chunk({'content':'partial'}),done=False),time.monotonic())

    def test_done_without_finish_is_not_success(self):
        with self.assertRaisesRegex(ValueError,'finish_reason'):
            live.assemble_sse(wire(chunk({'content':'partial'})),time.monotonic())

    def test_malformed_json_is_not_discarded(self):
        with self.assertRaises(json.JSONDecodeError):
            live.assemble_sse(io.BytesIO(b'data: {broken}\n\n'),time.monotonic())

    def test_error_after_partial_content_fails(self):
        with self.assertRaisesRegex(ValueError,'SSE error'):
            live.assemble_sse(wire(chunk({'content':'partial'}),{'error':{'code':'upstream_failure'}}),time.monotonic())

    def test_role_event_is_not_first_content_token(self):
        with patch.object(live.time,'monotonic',side_effect=[1,2,3]):
            result,metrics=live.assemble_sse(wire(chunk({'role':'assistant'}),chunk({'content':'hello'}),chunk(finish='stop')),0)
        self.assertEqual(1000,metrics['first_event_ms'])
        self.assertEqual(2000,metrics['ttft_ms'])
        self.assertEqual('hello',result['choices'][0]['message']['content'])

    def test_tool_fragments_reassemble_without_execution(self):
        result,metrics=live.assemble_sse(wire(
            chunk({'tool_calls':[{'index':0,'id':'call_1','type':'function','function':{'name':'weather','arguments':'{"city":'}}]}),
            chunk({'tool_calls':[{'index':0,'function':{'arguments':'"Helsinki"}'}}]}),
            chunk(finish='tool_calls',usage={'prompt_tokens':10,'completion_tokens':8,'total_tokens':18})),time.monotonic())
        self.assertEqual([],live.tool_violations(result,{'name':'weather','arguments':{'city':'Helsinki'}}))
        self.assertEqual([],live.check_envelope(result))
        self.assertTrue(metrics['done'])

    def test_wrong_tool_arguments_are_reported(self):
        r={'choices':[{'message':{'tool_calls':[{'id':'x','type':'function','function':{'name':'weather','arguments':'{}'}}]}}]}
        self.assertIn('wrong tool arguments',live.tool_violations(r,{'name':'weather','arguments':{'city':'Helsinki'}}))

    def test_error_200_is_counted_as_failure(self):
        row={'model_requested':'test','suite':'chat','stream':True,'status':200,'error':'truncated',
             'violations':[],'response':None,'latency_ms':10,'ttft_ms':None}
        self.assertEqual(0,live.summarize([row])['all']['passed'])

    def test_contracts_respect_adapter_support_and_stream_balance(self):
        records=build.assign(build.scenarios())
        self.assertEqual(60,len(records))
        self.assertEqual(30,sum(bool(r['body']['stream']) for r in records))
        for r in records:
            if r['suite'].startswith('tool'):
                self.assertNotEqual('claude-haiku-4-5',r['body']['model'])

    def test_public_conversation_filter_excludes_reviewed_pii(self):
        self.assertFalse(build.safe_path([{'labels':{'pii':{'value':.1}}}]))
        self.assertFalse(build.safe_path([{'synthetic':True}]))
        self.assertTrue(build.safe_path([{'labels':{'pii':{'value':0}}}]))

    def test_paid_plan_rejects_empty_duplicate_or_nan_rate(self):
        with self.assertRaises(ValueError):live.estimate_plan([])
        record=build.assign(build.scenarios())[0]
        with self.assertRaises(ValueError):live.estimate_plan([record,record])
        record['rates_per_million']=[float('nan'),1]
        with self.assertRaises(ValueError):live.estimate_plan([record])

    def test_paid_plan_requires_a_finite_output_bound(self):
        record=build.assign(build.scenarios())[0]
        record['body']['max_tokens']=0
        with self.assertRaises(ValueError):live.estimate_plan([record])


if __name__=='__main__':unittest.main()
