#ifndef CTDLIB_H
#define CTDLIB_H
// Minimal declarations of TDLib's JSON interface (libtdjson).
int td_create_client_id(void);
void td_send(int client_id, const char *request);
const char *td_receive(double timeout);
const char *td_execute(const char *request);
#endif
