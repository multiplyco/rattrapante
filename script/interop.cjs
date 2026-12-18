const assert = require('node:assert/strict');
const fs = require('node:fs');
const readline = require('node:readline');
const A = require('../target/interop/node_modules/@automerge/automerge');

if (process.argv[2] === 'document') {
  let doc = A.load(fs.readFileSync('target/interop/clojure.automerge'));
  assert.equal(doc.body, '😀Hello');
  assert.equal(doc.title.toString(), 'literal');
  assert.ok(doc.title instanceof A.ImmutableString);
  assert.equal(doc.count.value, 1);
  assert.deepEqual(doc.items, [1, 2]);
  doc = A.change(doc, d => {
    A.splice(d, ['body'], 2, 0, ' from JS ');
    d.count.increment(2);
    d.items.push(3);
    d.fromJS = 'collaborative';
  });
  fs.writeFileSync('target/interop/javascript.automerge', A.save(doc));
  console.log('Automerge 3.6.0 read and edited the Clojure document.');
} else if (process.argv[2] === 'view-point') {
  const [head, author, limit, actor] = process.argv.slice(3);
  const doc = A.load(fs.readFileSync('target/interop/view-clojure.automerge'), {actor: 'ab12', author: '02'});
  assert.equal(A.getAuthorForActor(doc, actor), author);
  const visible = A.getViewPoint(doc);
  const masked = {heads: [head], writeFrontier: {[author]: [limit]}};
  assert.deepEqual(visible, {heads: [head], writeFrontier: {}});
  const cited = A.view(doc, masked);
  assert.equal(cited.rate, 12);
  const replay = A.clone(cited);
  assert.equal(replay.rate, 12);
  assert.deepEqual(A.toJS(replay), {rate: 12});
  assert.deepEqual(A.getViewPoint(replay), masked);
  assert.equal(A.view(doc, visible).rate, 14);
  const review = A.maskAuthor(doc, author, [limit]);
  assert.deepEqual(A.getViewPoint(review), masked);
  assert.equal(review.rate, 12);
  assert.ok(A.diff(review, masked, visible).length > 0);
  const edited = A.change(review, d => { d.reviewed = true; });
  fs.writeFileSync('target/interop/view-javascript.automerge', A.save(edited));
} else if (process.argv[2] === 'reconciliation') {
  // Characterize the unmodified JS pin separately from the JVM assertions.
  const none = {defaultExpand: 'none'};
  const body = ['body'];
  const outline = ['outline'];
  const input = A.change(A.from({body: 'abcdef', outline: '', unicode: 'a😀bc'}), d => {
    A.mark(d, ['unicode'], {start: 1, end: 4, expand: 'none'}, 'strong', true);
    A.mark(d, body, {start: 0, end: 6, expand: 'none'}, 'bold', true);
    A.mark(d, body, {start: 2, end: 4, expand: 'none'}, 'italic', true);
    A.splitBlock(d, outline, 0, {
      type: 'paragraph', parents: ['blockquote', 'unordered-list-item'], attrs: {level: 2}
    });
  });
  // Both reads use UTF-16 after the astral character.
  assert.deepEqual(A.marks(input, ['unicode']), [{name: 'strong', value: true, start: 1, end: 4}]);
  assert.deepEqual(A.marksAt(input, ['unicode'], 3), {strong: true});
  assert.deepEqual(A.marksAt(input, ['unicode'], 4), {});
  const typeInside = doc => {
    const edited = A.change(A.clone(doc), d => A.splice(d, body, 2, 0, 'X'));
    return A.spans(edited, body).find(s => s.value.includes('X')).marks;
  };
  assert.deepEqual(typeInside(input), {bold: true});
  for (const append of [false, true]) {
    const spans = A.spans(input, body);
    if (append) spans.push({type: 'text', value: '!'});
    const replay = A.change(A.clone(input), d => A.updateSpans(d, body, spans, none));
    assert.equal(A.decodeChange(A.getLastLocalChange(replay)).ops.length, append ? 9 : 8);
    assert.equal(typeInside(replay), undefined);
  }
  const block = A.spans(input, outline)[0];
  block.value.parents.pop();
  const shortened = A.change(A.clone(input), d => A.updateSpans(d, outline, [block]));
  assert.deepEqual(A.spans(shortened, outline)[0].value.parents, ['blockquote']);
  const marked = A.change(A.from({body: ''}), d => {
    A.updateSpans(d, body, [{type: 'text', value: 'abc', marks: {bold: true}}]);
    A.splice(d, body, 3, 0, 'R');
    A.splice(d, body, 0, 0, 'L');
  });
  assert.equal(A.spans(marked, body)[1].value, 'abcR');
  fs.writeFileSync('target/interop/reconciliation-js.automerge', A.save(input));
} else if (process.argv[2] === 'reconciliation-check') {
  const doc = A.load(fs.readFileSync('target/interop/reconciliation-jvm.automerge'));
  const block = A.spans(doc, ['outline'])[0].value;
  assert.deepEqual(block.parents, ['blockquote']);
  assert.equal(block.type, 'paragraph');
  assert.equal(block.attrs.level, 3);
  assert.equal(doc.body, 'abcdef!');
  const typed = A.change(doc, d => A.splice(d, ['body'], 2, 0, 'X'));
  assert.deepEqual(A.spans(typed, ['body'])[0], {type: 'text', value: 'abX', marks: {bold: true}});
} else if (process.argv[2] === 'sync') {
  let doc = A.change(A.init(), d => { d.fromJS = 'over sync'; });
  let state = A.initSyncState();
  const input = readline.createInterface({ input: process.stdin });
  input.on('line', line => {
    if (line === 'save') {
      console.log(Buffer.from(A.save(doc)).toString('base64'));
      input.close();
      return;
    }
    if (line !== '-') [doc, state] = A.receiveSyncMessage(doc, state, Buffer.from(line, 'base64'));
    let message;
    [state, message] = A.generateSyncMessage(doc, state);
    console.log(message ? Buffer.from(message).toString('base64') : '-');
  });
} else if (process.argv[2] === 'rich-text') {
  let doc = A.load(fs.readFileSync('target/interop/rich-clojure.automerge'));
  const spans = A.spans(doc, ['body']);
  assert.equal(spans[0].type, 'block');
  assert.equal(spans[0].value.type.toString(), 'paragraph');
  assert.equal(spans[1].value, 'Hello');
  assert.equal(spans[1].marks.strong, true);
  const end = doc.endCursor.toString();
  assert.equal(A.getCursorPosition(doc, ['body'], end), doc.body.length);
  doc = A.change(doc, d => {
    A.splice(d, ['linked'], 4, 0, 'R');
    A.splice(d, ['linked'], 0, 0, 'L');
    A.updateBlock(d, ['body'], 0, {type: 'heading', parents: [], attrs: {level: 2}});
    A.splitBlock(d, ['body'], d.body.length, {type: 'paragraph', parents: []});
    A.splice(d, ['body'], d.body.length, 0, 'From JS');
    d.jsEndCursor = new A.ImmutableString(A.getCursor(d, ['body'], 'end'));
  });
  assert.deepEqual(A.spans(doc, ['linked']).map(s => [s.value, s.marks]), [
    ['L', {strong: true}], ['link', {strong: true, link: 'url'}], ['R', {strong: true}]
  ]);
  fs.writeFileSync('target/interop/rich-javascript.automerge', A.save(doc));
  console.log('Automerge 3.6.0 round-tripped blocks, marks and endpoint cursors.');
} else if (process.argv[2] === 'rich-check') {
  const doc = A.load(fs.readFileSync('target/interop/rich-final.automerge'));
  assert.equal(A.spans(doc, ['body'])[0].value.attrs.level, 3);
  assert.equal(A.spans(doc, ['body']).filter(s => s.type === 'block').length, 1);
  assert.equal(A.getCursorPosition(doc, ['body'], doc.jsEndCursor.toString()), doc.body.length);
} else throw new Error('Unknown interop mode');
