import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import label


class Tests(unittest.TestCase):
    def test_sampling(self):
        for size in (1, 19, 30, 100):
            top = [dict(rank=i, bm25=str(i)) for i in range(size)]
            pool = label.sample(top,'a')
            self.assertEqual(pool,label.sample(top,'a'))
            self.assertEqual(len({r['rank'] for r in pool}),min(30,size))
            self.assertTrue(all(r in pool for r in top[:10]))

    def test_hidden(self):
        result = dict(done_reason='stop',message=dict(content='{"relevance":2,"reason":"ok"}'))
        with patch.object(label,'api',return_value=result) as api:
            self.assertEqual(label.judge(0,dict(query='q',title='t',text='a',rank=3,split='train'))[0],2)
            self.assertEqual(set(json.loads(api.call_args.args[2]['messages'][1]['content'])),
                             {'query','title','text'})

    @patch('builtins.print')
    @patch('label.time.sleep')
    def test_truncated_reply(self, sleep, output):
        broken = dict(done_reason='stop', message=dict(content='{"relevance":1,"reason":"'))
        short = dict(done_reason='length', message=dict(content=''))
        valid = dict(done_reason='stop', message=dict(content='{"relevance":2,"reason":"ok"}'))
        with patch.object(label, 'api', side_effect=[broken, short, valid]) as api:
            self.assertEqual(label.judge(0, dict(query='q',title='t',text='a')), (2,'ok',512))
            self.assertEqual([c.args[2]['options']['num_predict'] for c in api.call_args_list],
                             [192,384,512])
            self.assertEqual(label.OPTIONS['num_predict'],192)

    @patch('builtins.print')
    def test_defer_and_retry(self, output):
        args = SimpleNamespace(action='label',serve=False,train_only=False,limit=None)
        with tempfile.TemporaryDirectory() as tmp, patch.object(label,'WORK',Path(tmp)), \
             patch.object(label,'api',return_value={'models':[dict(name=label.MODEL,digest='test')]}), \
             patch.object(label,'judge',side_effect=[label.InvalidJudgment('bad'),(3,'ok',192),(1,'ok',384)]):
            root = Path(tmp)
            (root/'pool.jsonl').write_text('\n'.join(json.dumps(dict(qid='q',docid=str(i),split='train')) for i in range(2)))
            with self.assertRaisesRegex(SystemExit, 'deferred'):
                label.run(args)
            self.assertEqual(label.rows(root/'deferred.tsv')[0]['docid'],'0')
            self.assertEqual(label.rows(root/'partial.tsv')[0]['docid'],'1')
            self.assertFalse((root/'audit/q_0.json').exists())
            self.assertFalse((root/'qrels.tsv').exists())
            label.run(args)
            self.assertEqual(label.rows(root/'deferred.tsv'),[])
            self.assertEqual(len(label.rows(root/'qrels.tsv')),2)

    @patch('builtins.print')
    def test_resume(self, _print):
        args = SimpleNamespace(action='label',serve=False,train_only=False,limit=1)
        with tempfile.TemporaryDirectory() as tmp, patch.object(label,'WORK',Path(tmp)), \
             patch.object(label,'api',return_value={'models':[dict(name=label.MODEL,digest='test')]}), \
             patch.object(label,'judge',return_value=(1,'test',192)) as judge:
            pool = Path(tmp)/'pool.jsonl'
            pool.write_text('\n'.join(json.dumps(dict(qid='q',docid=str(i),split='train')) for i in range(2)))
            label.run(args)
            self.assertFalse((Path(tmp)/'qrels.tsv').exists())
            partial = Path(tmp)/'partial.tsv'
            partial.unlink()
            label.run(SimpleNamespace(action='status', train_only=False))
            self.assertFalse(partial.exists())
            label.run(args)
            label.run(args)
            self.assertEqual(judge.call_count,2)
            self.assertEqual(len(label.rows(Path(tmp)/'qrels.tsv')),2)
            pool.write_text(pool.read_text().replace('train','test'))
            with self.assertRaises(ValueError):
                label.run(args)


if __name__=='__main__':
    unittest.main()
