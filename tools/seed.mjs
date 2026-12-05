import pg from 'pg';
import WsModule from 'ws';
import { Duplex } from 'node:stream';

// Usage: node seed.mjs <gatewayHost> <gatewayToken> <dbPassword> <database>
const [host, gwToken, password, database] = process.argv.slice(2);
if (!host || !gwToken || !password || !database) {
  console.error('args: host gwToken dbPassword database');
  process.exit(2);
}

const WebSocket = WsModule.WebSocket ?? WsModule.default ?? WsModule;
const url = `wss://${host}/v2?address=127.0.0.1:5432`;
const ws = new WebSocket(url, ['postgres'], {
  headers: { 'x-pocketpg-token': gwToken },
});

// The gateway speaks the PostgreSQL wire protocol inside binary websocket
// frames, so the driver needs a Duplex over the socket. Building it directly
// avoids depending on which helper the installed ws version exports.
const stream = new Duplex({
  read() {},
  write(chunk, _enc, cb) {
    if (ws.readyState === ws.OPEN) ws.send(chunk, { binary: true }, cb);
    else cb(new Error('websocket is not open'));
  },
  final(cb) {
    try { ws.close(); } catch {}
    cb();
  },
});
// node-postgres treats the stream as a socket and calls these; the websocket
// already handles framing and TLS, so they are no-ops here.
stream.setNoDelay = () => {};
stream.setKeepAlive = () => {};
stream.setTimeout = () => {};
stream.ref = () => {};
stream.unref = () => {};
// The driver dials the stream itself and waits for 'connect'; the websocket is
// the transport, so this reports the upgrade as the connection event.
stream.connect = () => {
  if (ws.readyState === 1) process.nextTick(() => stream.emit('connect'));
  else ws.once('open', () => stream.emit('connect'));
};

stream.on('error', (e) => console.error('stream error:', e.message));
ws.on('message', (data, isBinary) => {
  stream.push(Buffer.isBuffer(data) ? data : Buffer.from(data));
});
ws.on('close', () => { if (!stream.destroyed) stream.push(null); });
ws.on('error', (e) => { console.error('ws error:', e.message); if (!stream.destroyed) stream.destroy(e); });

const client = new pg.Client({
  user: 'postgres',
  password,
  database,
  stream,
  ssl: false,
  connectionTimeoutMillis: 20000,
});

const t0 = Date.now();
await client.connect();
console.log(`connected in ${Date.now() - t0} ms over ${url}`);

await client.query(`
  create table if not exists users (
    id serial primary key,
    email text unique not null,
    display_name text not null,
    birth_year int not null,
    city text not null,
    bio text,
    created_at timestamptz not null default now()
  );
  create table if not exists likes (
    id bigserial primary key,
    from_user int not null references users(id) on delete cascade,
    to_user int not null references users(id) on delete cascade,
    created_at timestamptz not null default now(),
    unique (from_user, to_user)
  );
  create table if not exists matches (
    id bigserial primary key,
    user_a int not null references users(id) on delete cascade,
    user_b int not null references users(id) on delete cascade,
    created_at timestamptz not null default now(),
    unique (user_a, user_b)
  );
  create table if not exists messages (
    id bigserial primary key,
    match_id bigint not null references matches(id) on delete cascade,
    sender int not null references users(id) on delete cascade,
    body text not null,
    sent_at timestamptz not null default now()
  );
  create index if not exists messages_match_idx on messages (match_id, sent_at desc);
  create index if not exists likes_to_idx on likes (to_user);
`);

await client.query(`
  insert into users (email, display_name, birth_year, city, bio)
  select 'user' || i || '@example.test',
         'Member ' || i,
         1965 + (i % 40),
         (array['Mumbai','Pune','Delhi','Bengaluru','Hyderabad','Chennai','Kolkata','Jaipur'])[1 + (i % 8)],
         'Seeded profile number ' || i
  from generate_series(1, 2000) i
  on conflict (email) do nothing;
`);

await client.query(`
  insert into likes (from_user, to_user)
  select distinct 1 + (random() * 1999)::int, 1 + (random() * 1999)::int
  from generate_series(1, 12000)
  on conflict do nothing;
`);

await client.query(`
  insert into matches (user_a, user_b)
  select least(from_user, to_user), greatest(from_user, to_user)
  from likes
  on conflict do nothing;
`);

await client.query(`
  insert into messages (match_id, sender, body, sent_at)
  select m.id,
         case when random() < 0.5 then m.user_a else m.user_b end,
         'seed message ' || g,
         now() - (random() * interval '30 days')
  from matches m
  cross join generate_series(1, 4) g;
`);

const counts = await client.query(`
  select (select count(*) from users) users,
         (select count(*) from likes) likes,
         (select count(*) from matches) matches,
         (select count(*) from messages) messages
`);
console.log('rows:', counts.rows[0]);

const sample = await client.query(
  `select u.email, u.city, count(l.id) as likes_given
     from users u left join likes l on l.from_user = u.id
    group by u.id order by likes_given desc, u.id limit 3`);
console.log('sample:', sample.rows);

await client.end();
console.log('done in', Date.now() - t0, 'ms');
