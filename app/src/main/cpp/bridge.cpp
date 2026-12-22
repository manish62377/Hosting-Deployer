#include <jni.h>
#include <string>
#include "node.h"
extern "C" JNIEXPORT void JNICALL Java_com_mannu_deployer_NodeService_startNode(JNIEnv* e, jobject, jstring js) {
  const char* s = e->GetStringUTFChars(js, nullptr);
  static std::string b = std::string("node") + '\0' + s + '\0';
  static char* argv[] = { &b[0], &b[5], nullptr };
  node::Start(2, argv);
}
