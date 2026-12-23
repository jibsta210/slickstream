// Checks firestore.rules against a LOCAL Firestore emulator. No dependencies.
//   java -jar cloud-firestore-emulator.jar --host 127.0.0.1 --port 8088
//   node scripts/firestore-rules.test.mjs
import { readFileSync } from 'node:fs'

const HOST = 'http://127.0.0.1:8088'
const PROJECT = `rules-test-${process.pid}`
const DB = `projects/${PROJECT}/databases/(default)`
const ROOT = `${HOST}/v1/${DB}/documents`

const b64 = o => Buffer.from(JSON.stringify(o)).toString('base64url')
const user = uid => `Bearer ${b64({ alg: 'none', typ: 'JWT' })}.${b64({ sub: uid, user_id: uid, aud: PROJECT, iss: `https://securetoken.google.com/${PROJECT}`, iat: 1, exp: 9999999999 })}.`
const OWNER = 'Bearer owner' // bypasses the rules, for setting up

const call = async (auth, method, url, body) => {
  const r = await fetch(url, { method, headers: { 'content-type': 'application/json', ...(auth && { authorization: auth }) }, body: body && JSON.stringify(body) })
  await r.text()
  return r.status
}
const value = v => v === null ? { nullValue: null } : v instanceof Date ? { timestampValue: v.toISOString() }
  : typeof v === 'number' ? { integerValue: String(v) } : typeof v === 'boolean' ? { booleanValue: v } : { stringValue: v }
const fields = o => Object.fromEntries(Object.entries(o).map(([k, v]) => [k, value(v)]))
/** One write; `now` fields get the server time. `merge` keeps the other fields and needs the doc to exist if asked. */
const write = (auth, path, data, { now = [], merge = false } = {}) => call(auth, 'POST', `${ROOT}:commit`, {
  writes: [{
    update: { name: `${DB}/documents/${path}`, fields: fields(data) },
    ...(merge && { updateMask: { fieldPaths: Object.keys(data) } }),
    updateTransforms: now.map(fieldPath => ({ fieldPath, setToServerValue: 'REQUEST_TIME' })),
  }],
})
const get = (auth, path) => call(auth, 'GET', `${ROOT}/${path}`)
const del = (auth, path) => call(auth, 'DELETE', `${ROOT}/${path}`)

let failed = 0
const check = async (name, expected, result) => {
  const status = await result
  const ok = expected === 'allow' ? status === 200 : expected === 'missing' ? status === 404 : status === 403
  if (!ok) failed++
  console.log(`${ok ? 'ok  ' : 'FAIL'} ${name}${ok ? '' : ` (expected ${expected}, got ${status})`}`)
}

const loaded = await call(null, 'PUT', `${HOST}/emulator/v1/projects/${PROJECT}:securityRules`, {
  rules: { files: [{ name: 'firestore.rules', content: readFileSync(new URL('../firestore.rules', import.meta.url), 'utf8') }] },
})
if (loaded !== 200) { console.error(`rules did not load: ${loaded}`); process.exit(1) }

const phone = user('phone'), other = user('other')
const waiting = [{ status: 'waiting' }, { now: ['createdAt'] }]
const claim = [{ idToken: 'tok', name: 'A', email: null, photoUrl: null }, { now: ['claimedAt'], merge: true }]
const old = new Date(Date.now() - 11 * 60_000)

// The pairing flow exactly as the app does it
await check('TV checks an unused code', 'missing', get(null, 'pairing/123456'))
await check('TV creates its code', 'allow', write(null, 'pairing/123456', ...waiting))
await check('TV polls while waiting', 'allow', get(null, 'pairing/123456'))
await check('phone claims the code', 'allow', write(phone, 'pairing/123456', ...claim))
await check('TV reads the claim', 'allow', get(null, 'pairing/123456'))
await check('second claim is refused', 'deny', write(other, 'pairing/123456', ...claim))
await check('live code cannot be reset', 'deny', write(null, 'pairing/123456', ...waiting))
await check('nobody lists codes', 'deny', get(null, 'pairing'))
await check('signed-in users cannot list codes', 'deny', get(other, 'pairing'))
await check('query over codes is refused', 'deny', call(null, 'POST', `${ROOT}:runQuery`, { structuredQuery: { from: [{ collectionId: 'pairing' }] } }))
await check('TV deletes its code', 'allow', del(null, 'pairing/123456'))

// Abuse
await check('mistyped code stores nothing', 'deny', write(phone, 'pairing/222222', ...claim))
await check('token on create is refused', 'deny', write(phone, 'pairing/222222', { status: 'waiting', idToken: 'x' }, { now: ['createdAt'] }))
await check('invented createdAt is refused', 'deny', write(null, 'pairing/222222', { status: 'waiting', createdAt: new Date(Date.now() + 9e8) }))
await check('odd code is refused', 'deny', write(null, 'pairing/hello', ...waiting))
await write(null, 'pairing/333333', ...waiting)
await check('claim without a session is refused', 'deny', write(null, 'pairing/333333', ...claim))
await check('claim with extra fields is refused', 'deny', write(phone, 'pairing/333333', { ...claim[0], junk: 'x' }, claim[1]))
await check('claim cannot extend the lifetime', 'deny', write(phone, 'pairing/333333', claim[0], { now: ['claimedAt', 'createdAt'], merge: true }))
await check('claim with a huge token is refused', 'deny', write(phone, 'pairing/333333', { ...claim[0], idToken: 'x'.repeat(9000) }, claim[1]))
await check('claim with a huge name is refused', 'deny', write(phone, 'pairing/333333', { ...claim[0], name: 'x'.repeat(3000) }, claim[1]))
await write(OWNER, 'pairing/444444', { status: 'waiting', createdAt: old, idToken: 'left behind' })
await check('expired token cannot be read', 'deny', get(null, 'pairing/444444'))
await write(OWNER, 'pairing/555555', { status: 'waiting', createdAt: old })
await check('expired code cannot be claimed', 'deny', write(phone, 'pairing/555555', ...claim))
await check('expired code can be reused by a TV', 'allow', write(null, 'pairing/444444', ...waiting))
await write(OWNER, 'pairing/666666', { idToken: 'no createdAt' })
await check('token without a date cannot be read', 'deny', get(null, 'pairing/666666'))
await check('code without a date can be reused', 'allow', write(null, 'pairing/666666', ...waiting))

// Private data
await check('own library write', 'allow', write(phone, 'users/phone/history/x', { deleted: true, updatedAt: 1 }))
await check('own library read', 'allow', get(phone, 'users/phone/history'))
await check('someone else\'s library', 'deny', get(other, 'users/phone/history'))
await check('signed-out library read', 'deny', get(null, 'users/phone/history/x'))
await check('signed-out library write', 'deny', write(null, 'users/phone/history/x', { a: 1 }))

// Diagnostics
const install = 'diagnostics/0b5e7a52-1c7e-4e0b-9a53-1f6f3f3a9c11'
await check('app reports an event', 'allow', write(null, `${install}/events/e1`, { event: 'x', versionName: '1', device: 'd', sdk: 34, at: new Date() }))
await check('reports cannot be read', 'deny', get(null, `${install}/events/e1`))
await check('reports cannot be changed', 'deny', write(null, `${install}/events/e1`, { event: 'y' }))
await check('made-up install id', 'deny', write(null, 'diagnostics/me/events/e1', { event: 'x' }))
await check('anything else', 'deny', write(phone, 'other/doc', { a: 1 }))

console.log(failed ? `${failed} FAILED` : 'all passed')
process.exit(failed ? 1 : 0)
