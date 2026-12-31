import {
  exportJWK,
  generateKeyPair,
  SignJWT,
} from "jsr:@panva/jose@6.3.1";

const TEST_KID = "nova-ping-billing-test-key";
const keyPair = await generateKeyPair("RS256");
const publicJwk = await exportJWK(keyPair.publicKey);
publicJwk.alg = "RS256";
publicJwk.use = "sig";
publicJwk.kid = TEST_KID;

export const testSupabaseEnv = {
  url: "http://mocksupabase",
  publishableKeys: { default: "sb_publishable_test" },
  secretKeys: { default: "sb_secret_test" },
  jwks: { keys: [publicJwk] },
};

export function installTestSupabaseEnv(): () => void {
  const keys = [
    "SUPABASE_URL",
    "SUPABASE_PUBLISHABLE_KEYS",
    "SUPABASE_SECRET_KEYS",
    "SUPABASE_JWKS",
  ];
  const previous = new Map(keys.map((key) => [key, Deno.env.get(key)]));

  Deno.env.set("SUPABASE_URL", testSupabaseEnv.url);
  Deno.env.set("SUPABASE_PUBLISHABLE_KEYS", JSON.stringify(testSupabaseEnv.publishableKeys));
  Deno.env.set("SUPABASE_SECRET_KEYS", JSON.stringify(testSupabaseEnv.secretKeys));
  Deno.env.set("SUPABASE_JWKS", JSON.stringify(testSupabaseEnv.jwks));

  return () => {
    for (const key of keys) {
      const value = previous.get(key);
      if (value === undefined) Deno.env.delete(key);
      else Deno.env.set(key, value);
    }
  };
}

export async function createUserToken(subject: string): Promise<string> {
  return await new SignJWT({
    sub: subject,
    role: "authenticated",
    email: `${subject}@invalid.example`,
  })
    .setProtectedHeader({ alg: "RS256", kid: TEST_KID })
    .setIssuedAt()
    .setExpirationTime("5m")
    .sign(keyPair.privateKey);
}
