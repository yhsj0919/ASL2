import { PGlite } from '@electric-sql/pglite'
import { PGLiteSocketServer } from '@electric-sql/pglite-socket'
console.log('Opening PostgreSQL')
import { existsSync } from 'node:fs'
const existing = existsSync('/store/pgdata/PG_VERSION')
const db = await PGlite.create('/store/pgdata')
console.log((await db.query('select version()')).rows[0].version)
const server = new PGLiteSocketServer({ db, host: '127.0.0.1', port: 5432 })
await server.start()
console.log('Ready for JDBC')
console.log(existing ? 'Existing cluster' : 'New cluster')
process.once('SIGTERM', async () => {
  await server.stop()
  await db.close()
  process.exit(0)
})
