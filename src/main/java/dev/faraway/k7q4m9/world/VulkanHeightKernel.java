package dev.faraway.k7q4m9.world;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.vulkan.VK10.*;

/** Single-owner compute queue with persistent coherent storage and no render-thread callbacks. */
final class VulkanHeightKernel implements AutoCloseable {
    static final int CAPACITY=32768;
    private VkInstance instance;
    private VkPhysicalDevice physical;
    private VkDevice device;
    private VkQueue queue;
    private VkCommandBuffer command;
    private long pool,descriptorLayout,descriptors,set,layout,pipeline,fence;
    private final Storage[] storage={new Storage(),new Storage(),new Storage()};
    private String adapter;

    static VulkanHeightKernel open(WorldgenProgram program){
        var kernel=new VulkanHeightKernel();
        try(var stack=MemoryStack.stackPush()){
            kernel.initialize(stack,program);
            return kernel;
        }catch(Throwable failed){kernel.close();throw failed;}
    }
    String adapter(){return adapter;}
    private static void check(int code,String action){
        if(code!=VK_SUCCESS)throw new IllegalStateException(action+" failed ("+code+")");
    }
    private void initialize(MemoryStack s,WorldgenProgram program){
        var ptr=s.mallocPointer(1);
        var app=VkApplicationInfo.calloc(s).sType$Default().pApplicationName(s.UTF8("FarAway")).apiVersion(VK_API_VERSION_1_0);
        var info=VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
        check(vkCreateInstance(info,null,ptr),"vkCreateInstance");
        instance=new VkInstance(ptr.get(0),info);
        var count=s.ints(0);
        check(vkEnumeratePhysicalDevices(instance,count,null),"enumerate adapters");
        var devices=s.mallocPointer(count.get(0));
        check(vkEnumeratePhysicalDevices(instance,count,devices),"read adapters");
        int best=-1,family=-1;
        for(int i=0;i<devices.remaining();i++){
            var candidate=new VkPhysicalDevice(devices.get(i),instance);
            var props=VkPhysicalDeviceProperties.malloc(s);
            vkGetPhysicalDeviceProperties(candidate,props);
            vkGetPhysicalDeviceQueueFamilyProperties(candidate,count,null);
            var families=VkQueueFamilyProperties.malloc(count.get(0),s);
            vkGetPhysicalDeviceQueueFamilyProperties(candidate,count,families);
            for(int j=0;j<families.capacity();j++){
                int flags=families.get(j).queueFlags();
                if((flags&VK_QUEUE_COMPUTE_BIT)==0 || props.deviceType()==VK_PHYSICAL_DEVICE_TYPE_CPU)continue;
                int score=(props.deviceType()==VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU?2:0)+((flags&VK_QUEUE_GRAPHICS_BIT)==0?1:0);
                if(score>best){physical=candidate;family=j;best=score;adapter=props.deviceNameString();}
            }
        }
        if(family<0)throw new IllegalStateException("No hardware compute queue");
        var queues=VkDeviceQueueCreateInfo.calloc(1,s);
        queues.get(0).sType$Default().queueFamilyIndex(family).pQueuePriorities(s.floats(1f));
        var deviceInfo=VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
        check(vkCreateDevice(physical,deviceInfo,null,ptr),"vkCreateDevice");
        device=new VkDevice(ptr.get(0),physical,deviceInfo);
        vkGetDeviceQueue(device,family,0,ptr);
        queue=new VkQueue(ptr.get(0),device);

        var out=s.mallocLong(1);
        check(vkCreateCommandPool(device,VkCommandPoolCreateInfo.calloc(s).sType$Default()
            .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(family),null,out),"create command pool");
        pool=out.get(0);
        check(vkAllocateCommandBuffers(device,VkCommandBufferAllocateInfo.calloc(s).sType$Default()
            .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1),ptr),"allocate command buffer");
        command=new VkCommandBuffer(ptr.get(0),device);
        check(vkCreateFence(device,VkFenceCreateInfo.calloc(s).sType$Default(),null,out),"create fence");
        fence=out.get(0);

        storage[0].allocate(s,CAPACITY*4);
        storage[1].allocate(s,Math.max(4,program.permutations.length*4));
        storage[1].mapped.asIntBuffer().put(program.permutations);
        storage[2].allocate(s,CAPACITY*8);
        var bindings=VkDescriptorSetLayoutBinding.calloc(3,s);
        for(int i=0;i<3;i++)bindings.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
            .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
        check(vkCreateDescriptorSetLayout(device,VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default()
            .pBindings(bindings),null,out),"create descriptor layout");
        descriptorLayout=out.get(0);
        var sizes=VkDescriptorPoolSize.calloc(1,s);
        sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(3);
        check(vkCreateDescriptorPool(device,VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(1)
            .pPoolSizes(sizes),null,out),"create descriptor pool");
        descriptors=out.get(0);
        check(vkAllocateDescriptorSets(device,VkDescriptorSetAllocateInfo.calloc(s).sType$Default()
            .descriptorPool(descriptors).pSetLayouts(s.longs(descriptorLayout)),out),"allocate descriptors");
        set=out.get(0);
        var writes=VkWriteDescriptorSet.calloc(3,s);
        for(int i=0;i<3;i++){
            var buffer=VkDescriptorBufferInfo.calloc(1,s);
            buffer.get(0).buffer(storage[i].buffer).range(storage[i].mapped.capacity());
            writes.get(i).sType$Default().dstSet(set).dstBinding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1).pBufferInfo(buffer);
        }
        vkUpdateDescriptorSets(device,writes,null);
        var push=VkPushConstantRange.calloc(1,s);
        push.get(0).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(16);
        check(vkCreatePipelineLayout(device,VkPipelineLayoutCreateInfo.calloc(s).sType$Default()
            .pSetLayouts(s.longs(descriptorLayout)).pPushConstantRanges(push),null,out),"create pipeline layout");
        layout=out.get(0);
        long module=shader(s,program.source);
        try{
            var pipelines=VkComputePipelineCreateInfo.calloc(1,s);
            pipelines.get(0).sType$Default().layout(layout).stage().sType$Default().module(module)
                .stage(VK_SHADER_STAGE_COMPUTE_BIT).pName(s.UTF8("main"));
            check(vkCreateComputePipelines(device,0,pipelines,null,out),"create surface pipeline");
            pipeline=out.get(0);
        }finally{vkDestroyShaderModule(device,module,null);}
    }

    private long shader(MemoryStack s,String source){
        long compiler=shaderc_compiler_initialize();
        if(compiler==0)throw new IllegalStateException("Shader compiler unavailable");
        try{
            // Seed-specific density graphs can exceed LWJGL's per-thread stack.
            ByteBuffer sourceBytes=MemoryUtil.memUTF8(source,false);
            long compiled;
            try{
                compiled=shaderc_compile_into_spv(compiler,sourceBytes,shaderc_compute_shader,s.UTF8("surface.comp"),s.UTF8("main"),0L);
            }finally{MemoryUtil.memFree(sourceBytes);}
            if(compiled==0)throw new IllegalStateException("Surface shader compilation failed");
            try{
                if(shaderc_result_get_compilation_status(compiled)!=shaderc_compilation_status_success)
                    throw new IllegalArgumentException(shaderc_result_get_error_message(compiled));
                var out=s.mallocLong(1);
                check(vkCreateShaderModule(device,VkShaderModuleCreateInfo.calloc(s).sType$Default()
                    .pCode(shaderc_result_get_bytes(compiled)),null,out),"create shader module");
                return out.get(0);
            }finally{shaderc_result_release(compiled);}
        }finally{shaderc_compiler_release(compiler);}
    }

    private final class Storage {
        long buffer,memory;
        ByteBuffer mapped;
        void allocate(MemoryStack s,int bytes){
            var out=s.mallocLong(1);
            var info=VkBufferCreateInfo.calloc(s).sType$Default().size(bytes)
                .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            check(vkCreateBuffer(device,info,null,out),"create storage buffer");
            buffer=out.get(0);
            var req=VkMemoryRequirements.malloc(s);
            vkGetBufferMemoryRequirements(device,buffer,req);
            var props=VkPhysicalDeviceMemoryProperties.malloc(s);
            vkGetPhysicalDeviceMemoryProperties(physical,props);
            int flags=VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            int type=-1;
            for(int i=0;i<props.memoryTypeCount();i++)if((req.memoryTypeBits()&(1<<i))!=0
                && (props.memoryTypes(i).propertyFlags()&flags)==flags){type=i;break;}
            if(type<0)throw new IllegalStateException("No coherent storage memory");
            check(vkAllocateMemory(device,VkMemoryAllocateInfo.calloc(s).sType$Default().allocationSize(req.size())
                .memoryTypeIndex(type),null,out),"allocate storage");
            memory=out.get(0);
            check(vkBindBufferMemory(device,buffer,memory,0),"bind storage");
            var ptr=s.mallocPointer(1);
            check(vkMapMemory(device,memory,0,bytes,0,ptr),"map storage");
            mapped=MemoryUtil.memByteBuffer(ptr.get(0),bytes).order(ByteOrder.nativeOrder());
        }
        void close(){
            if(mapped!=null)vkUnmapMemory(device,memory);
            if(buffer!=0)vkDestroyBuffer(device,buffer,null);
            if(memory!=0)vkFreeMemory(device,memory,null);
        }
    }

    int[] dispatch(int[] coordinates,int count,int minY,int maxY){
        if(count<1 || count>CAPACITY)throw new IllegalArgumentException("Invalid dispatch size");
        storage[2].mapped.asIntBuffer().put(coordinates,0,count*2);
        try(var s=MemoryStack.stackPush()){
            check(vkResetCommandBuffer(command,0),"reset command buffer");
            check(vkBeginCommandBuffer(command,VkCommandBufferBeginInfo.calloc(s).sType$Default()
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),"begin dispatch");
            vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
            vkCmdBindDescriptorSets(command,VK_PIPELINE_BIND_POINT_COMPUTE,layout,0,s.longs(set),null);
            vkCmdPushConstants(command,layout,VK_SHADER_STAGE_COMPUTE_BIT,0,s.ints(minY,maxY+1,count,0));
            vkCmdDispatch(command,Math.ceilDiv(count,64),1,1);
            var barrier=VkMemoryBarrier.calloc(1,s);
            barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,barrier,null,null);
            check(vkEndCommandBuffer(command),"end dispatch");
            check(vkResetFences(device,fence),"reset fence");
            var submit=VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(command.address()));
            check(vkQueueSubmit(queue,submit,fence),"submit surface dispatch");
            check(vkWaitForFences(device,fence,true,5_000_000_000L),"wait for surface heights");
        }
        var result=new int[count];
        storage[0].mapped.asIntBuffer().get(result);
        return result;
    }

    @Override public void close(){
        if(device!=null){
            vkDeviceWaitIdle(device);
            if(pipeline!=0)vkDestroyPipeline(device,pipeline,null);
            if(layout!=0)vkDestroyPipelineLayout(device,layout,null);
            if(descriptors!=0)vkDestroyDescriptorPool(device,descriptors,null);
            if(descriptorLayout!=0)vkDestroyDescriptorSetLayout(device,descriptorLayout,null);
            if(fence!=0)vkDestroyFence(device,fence,null);
            if(pool!=0)vkDestroyCommandPool(device,pool,null);
            for(var item:storage)item.close();
            vkDestroyDevice(device,null);
        }
        if(instance!=null)vkDestroyInstance(instance,null);
    }
}
